package com.swiftload.app

import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted file format of the Private vault (pure JVM, covered by unit tests).
 *
 * AES-256-GCM in independent chunks so that big videos never have to fit in memory and the player can seek:
 *
 *   header  "VDM1" + chunk size (int)                                  8 bytes
 *   chunk i  [12-byte random IV][ciphertext of up to CHUNK bytes][16-byte tag]
 *
 * Every chunk is authenticated with AAD = header + chunk index + "last chunk" flag, so chunks cannot be
 * swapped, re-ordered, dropped or the file cut short without decryption failing.
 * The last chunk holds 1..CHUNK bytes (0 only for an empty file).
 */
object VaultCrypto {
    const val CHUNK = 64 * 1024
    private const val IV = 12
    private const val TAG = 16
    const val OVERHEAD = IV + TAG
    private val MAGIC = byteArrayOf('V'.code.toByte(), 'D'.code.toByte(), 'M'.code.toByte(), '1'.code.toByte())
    const val HEADER = 8
    private val random = SecureRandom()

    private fun header(): ByteArray = ByteBuffer.allocate(HEADER).put(MAGIC).putInt(CHUNK).array()

    private fun aad(index: Long, last: Boolean): ByteArray =
        ByteBuffer.allocate(HEADER + 9).put(header()).putLong(index).put(if (last) 1 else 0).array()

    /** Plain size of an encrypted file of [encLength] bytes. */
    fun plainSize(encLength: Long): Long {
        val body = encLength - HEADER
        if (body < OVERHEAD) return 0
        val chunks = (body + CHUNK + OVERHEAD - 1) / (CHUNK + OVERHEAD)
        return body - chunks * OVERHEAD
    }

    /** Stream that encrypts everything written to it into [out] (closes [out] on close). */
    fun encrypt(out: OutputStream, key: SecretKey): OutputStream = EncryptingStream(out, key)

    fun encryptBytes(plain: ByteArray, key: SecretKey): ByteArray {
        val bos = java.io.ByteArrayOutputStream(plain.size + HEADER + OVERHEAD * (plain.size / CHUNK + 1))
        encrypt(bos, key).use { it.write(plain) }
        return bos.toByteArray()
    }

    fun decryptBytes(enc: ByteArray, key: SecretKey): ByteArray {
        val tmp = File.createTempFile("vdm", ".enc")
        try {
            tmp.writeBytes(enc)
            return Reader(tmp, key).use { r -> r.inputStream(0).readBytes() }
        } finally {
            tmp.delete()
        }
    }

    private class EncryptingStream(out: OutputStream, private val key: SecretKey) : FilterOutputStream(out) {
        private val buf = ByteArray(CHUNK)
        private var len = 0
        private var index = 0L
        private var closed = false
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")

        init { out.write(header()) }

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, length: Int) {
            var o = off
            var left = length
            while (left > 0) {
                // A full buffer is only written once more data arrives, so the last chunk is never empty
                if (len == CHUNK) flushChunk(last = false)
                val n = minOf(left, CHUNK - len)
                System.arraycopy(b, o, buf, len, n)
                len += n; o += n; left -= n
            }
        }

        private fun flushChunk(last: Boolean) {
            val iv = ByteArray(IV).also { random.nextBytes(it) }
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG * 8, iv))
            cipher.updateAAD(aad(index, last))
            val ct = cipher.doFinal(buf, 0, len)
            out.write(iv)
            out.write(ct)
            index++
            len = 0
        }

        override fun flush() = out.flush()

        override fun close() {
            if (closed) return
            closed = true
            try { flushChunk(last = true); out.flush() } finally { out.close() }
        }
    }

    /** Random-access decryption of one encrypted file (used by the player and for streaming). */
    class Reader(file: File, private val key: SecretKey) : Closeable {
        private val raf = RandomAccessFile(file, "r")
        private val encLength = raf.length()
        val size: Long = plainSize(encLength)
        private val chunks: Long = if (encLength - HEADER < OVERHEAD) 0 else
            (encLength - HEADER + CHUNK + OVERHEAD - 1) / (CHUNK + OVERHEAD)
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var cachedIndex = -1L
        private var cached = ByteArray(0)

        init {
            val h = ByteArray(HEADER)
            raf.seek(0)
            if (encLength < HEADER) throw IOException("Not a vault file")
            raf.readFully(h)
            if (!h.contentEquals(header())) throw IOException("Not a vault file")
            if (chunks == 0L) throw IOException("Vault file is damaged")
        }

        /** Decrypted bytes of chunk [i] (cached, so sequential small reads are cheap). */
        @Synchronized
        fun chunk(i: Long): ByteArray {
            if (i == cachedIndex) return cached
            if (i < 0 || i >= chunks) throw EOFException()
            val start = HEADER + i * (CHUNK + OVERHEAD)
            val encLen = minOf((CHUNK + OVERHEAD).toLong(), encLength - start).toInt()
            val data = ByteArray(encLen)
            raf.seek(start)
            raf.readFully(data)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG * 8, data, 0, IV))
            cipher.updateAAD(aad(i, last = i == chunks - 1))
            cached = cipher.doFinal(data, IV, encLen - IV)
            cachedIndex = i
            return cached
        }

        /** Copies up to [len] plain bytes from [position]; returns -1 at the end. */
        fun read(position: Long, dst: ByteArray, off: Int, len: Int): Int {
            if (position >= size) return -1
            val c = chunk(position / CHUNK)
            val inChunk = (position % CHUNK).toInt()
            val n = minOf(len, c.size - inChunk)
            System.arraycopy(c, inChunk, dst, off, n)
            return n
        }

        fun inputStream(from: Long = 0): InputStream = object : InputStream() {
            private var pos = from
            override fun read(): Int {
                val b = ByteArray(1)
                return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xFF
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val n = this@Reader.read(pos, b, off, len)
                if (n > 0) pos += n
                return n
            }
            override fun skip(n: Long): Long {
                val s = minOf(n, size - pos).coerceAtLeast(0)
                pos += s
                return s
            }
            override fun available(): Int = minOf(Int.MAX_VALUE.toLong(), size - pos).toInt()
            override fun close() = this@Reader.close()
        }

        override fun close() = raf.close()
    }
}
