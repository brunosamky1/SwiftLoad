package com.swiftload.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random
import javax.crypto.KeyGenerator

class VaultCryptoTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val C = VaultCrypto.CHUNK

    private fun roundTrip(size: Int) {
        val plain = ByteArray(size).also { Random(size.toLong()).nextBytes(it) }
        val enc = VaultCrypto.encryptBytes(plain, key)
        assertEquals(size.toLong(), VaultCrypto.plainSize(enc.size.toLong()))
        assertArrayEquals(plain, VaultCrypto.decryptBytes(enc, key))
        // The plain text must not appear in the encrypted file
        if (size >= 64) assertFalse(String(enc, Charsets.ISO_8859_1).contains(String(plain, 0, 64, Charsets.ISO_8859_1)))
    }

    @Test fun roundTripsAllChunkBoundaries() {
        listOf(0, 1, 100, C - 1, C, C + 1, 2 * C, 3 * C + 5).forEach(::roundTrip)
    }

    @Test fun randomAccessRead() {
        val plain = ByteArray(3 * C + 777).also { Random(7).nextBytes(it) }
        val f = File.createTempFile("vault", ".enc")
        try {
            f.writeBytes(VaultCrypto.encryptBytes(plain, key))
            VaultCrypto.Reader(f, key).use { r ->
                assertEquals(plain.size.toLong(), r.size)
                for (pos in listOf(0L, 5L, C - 3L, C.toLong(), 2L * C + 11, plain.size - 1L)) {
                    val buf = ByteArray(10)
                    val n = r.read(pos, buf, 0, 10)
                    assertTrue(n > 0)
                    for (i in 0 until n) assertEquals(plain[(pos + i).toInt()], buf[i])
                }
                assertEquals(-1, r.read(plain.size.toLong(), ByteArray(4), 0, 4))
            }
        } finally { f.delete() }
    }

    @Test fun tamperingIsDetected() {
        val enc = VaultCrypto.encryptBytes(ByteArray(2 * C + 10) { it.toByte() }, key)
        val bad = enc.copyOf().also { it[VaultCrypto.HEADER + 40] = (it[VaultCrypto.HEADER + 40] + 1).toByte() }
        assertTrue(runCatching { VaultCrypto.decryptBytes(bad, key) }.isFailure)
        // Cutting off the last chunk must fail too (the new last chunk is not flagged "last")
        val cut = enc.copyOf(VaultCrypto.HEADER + 2 * (C + VaultCrypto.OVERHEAD))
        assertTrue(runCatching { VaultCrypto.decryptBytes(cut, key) }.isFailure)
    }

    @Test fun wrongKeyFails() {
        val other = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val enc = VaultCrypto.encryptBytes("secret".toByteArray(), key)
        assertTrue(runCatching { VaultCrypto.decryptBytes(enc, other) }.isFailure)
    }
}
