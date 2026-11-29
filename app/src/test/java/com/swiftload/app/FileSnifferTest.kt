package com.swiftload.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FileSnifferTest {
    private fun bytes(vararg b: Int) = ByteArray(64).also { b.forEachIndexed { i, v -> it[i] = v.toByte() } }
    private fun text(s: String) = s.toByteArray(Charsets.ISO_8859_1).copyOf(64)
    private fun ftyp(brand: String) = ByteArray(64).also { System.arraycopy("\u0000\u0000\u0000\u0018ftyp$brand".toByteArray(Charsets.ISO_8859_1), 0, it, 0, 12) }

    private fun zip(vararg names: String): File {
        val f = File.createTempFile("sniff", ".bin")
        ZipOutputStream(f.outputStream()).use { z -> names.forEach { z.putNextEntry(ZipEntry(it)); z.write(1); z.closeEntry() } }
        return f
    }

    @Test fun magicNumbers() {
        assertEquals("pdf", FileSniffer.sniff(text("%PDF-1.7"))?.ext)
        assertEquals("mp4", FileSniffer.sniff(ftyp("isom"))?.ext)
        assertEquals("mov", FileSniffer.sniff(ftyp("qt  "))?.ext)
        assertEquals("m4a", FileSniffer.sniff(ftyp("M4A "))?.ext)
        assertEquals("mkv", FileSniffer.sniff(bytes(0x1A, 0x45, 0xDF, 0xA3, 0x01))?.ext)
        assertEquals("webm", FileSniffer.sniff(ByteArray(64).also { val s = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "....webm".toByteArray(); System.arraycopy(s, 0, it, 0, s.size) })?.ext)
        assertEquals("mp3", FileSniffer.sniff(text("ID3\u0004"))?.ext)
        assertEquals("mp3", FileSniffer.sniff(bytes(0xFF, 0xFB, 0x90))?.ext)
        assertEquals("aac", FileSniffer.sniff(bytes(0xFF, 0xF1, 0x50))?.ext)
        assertEquals("ogg", FileSniffer.sniff(text("OggS"))?.ext)
        assertEquals("wav", FileSniffer.sniff(text("RIFF\u0000\u0000\u0000\u0000WAVE"))?.ext)
        assertEquals("webp", FileSniffer.sniff(text("RIFF\u0000\u0000\u0000\u0000WEBP"))?.ext)
        assertEquals("jpg", FileSniffer.sniff(bytes(0xFF, 0xD8, 0xFF, 0xE0))?.ext)
        assertEquals("png", FileSniffer.sniff(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))?.ext)
        assertEquals("gif", FileSniffer.sniff(text("GIF89a"))?.ext)
        assertEquals("rar", FileSniffer.sniff(text("Rar!\u001A\u0007"))?.ext)
        assertEquals("7z", FileSniffer.sniff(bytes(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C))?.ext)
        assertNull(FileSniffer.sniff(text("<!doctype html>")))
    }

    @Test fun zipFamily() {
        val apk = zip("AndroidManifest.xml", "classes.dex", "resources.arsc")
        val xapk = zip("manifest.json", "com.example.apk", "icon.png")
        val docx = zip("[Content_Types].xml", "word/document.xml")
        val plain = zip("a.txt", "b/c.jpg")
        try {
            assertEquals(FileSniffer.APK_MIME, FileSniffer.sniffFile(apk)?.mime)
            assertTrue(FileSniffer.sniffFile(apk)!!.isApk)
            assertTrue(FileSniffer.sniffFile(xapk)!!.isXapk)
            assertEquals("docx", FileSniffer.sniffFile(docx)?.ext)
            assertEquals("zip", FileSniffer.sniffFile(plain)?.ext)
            // The same through a stream (content:// uri)
            assertEquals("apk", FileSniffer.sniffStream { apk.inputStream() }?.ext)
        } finally { listOf(apk, xapk, docx, plain).forEach { it.delete() } }
    }

    @Test fun renaming() {
        val apk = FileSniffer.Kind("apk", FileSniffer.APK_MIME)
        val mp4 = FileSniffer.Kind("mp4", "video/mp4")
        assertEquals("uptodown-com.apk", FileSniffer.fixedName("uptodown-com.bin", apk))
        assertEquals("video.mp4", FileSniffer.fixedName("video", mp4))
        assertEquals("clip.mp4", FileSniffer.fixedName("clip.dat", mp4))
        assertEquals("page.apk", FileSniffer.fixedName("page.html", apk))
        assertEquals("my app 1.2.apk", FileSniffer.fixedName("my app 1.2.apk", apk))
        assertFalse(FileSniffer.needsRename("film.mov", mp4))
        assertFalse(FileSniffer.needsRename("game.apk", apk))
        assertEquals("Version 1.2.apk", FileSniffer.fixedName("Version 1.2", apk))
        assertTrue(FileSniffer.needsRename("photo.jpg", mp4))
    }

    @Test fun tinyOrEmptyFiles() {
        assertNull(FileSniffer.sniff(ByteArray(0)))
        assertNull(FileSniffer.sniff(byteArrayOf(0x25)))
        val out = ByteArrayOutputStream()
        assertNull(FileSniffer.sniffStream { out.toByteArray().inputStream() })
    }
}
