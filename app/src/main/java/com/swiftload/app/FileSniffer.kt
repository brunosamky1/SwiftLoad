package com.swiftload.app

import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Finds a file's REAL type from its first bytes ("magic numbers") instead of trusting the server's name or
 * Content-Type (e.g. "uptodown-com.bin" that is really an APK). Pure Kotlin, covered by JVM unit tests.
 */
object FileSniffer {
    data class Kind(val ext: String, val mime: String) {
        val isApk get() = ext == "apk"
        val isXapk get() = ext == "xapk"
    }

    const val APK_MIME = "application/vnd.android.package-archive"
    const val XAPK_MIME = "application/xapk-package-archive"

    /** Names that say nothing about the content: these always get the real extension. */
    private val GENERIC = setOf("", "bin", "dat", "tmp", "temp", "download", "file", "octet-stream", "unknown",
        "php", "asp", "aspx", "jsp", "cgi", "htm", "html", "do", "action")

    /** Extensions that already match each real type (no rename then). */
    private val SAME = mapOf(
        "mp4" to setOf("mp4", "m4v", "mov", "3gp"), "mov" to setOf("mov", "mp4", "qt"), "m4a" to setOf("m4a", "m4b", "aac", "mp4"),
        "mkv" to setOf("mkv", "mka", "mk3d"), "webm" to setOf("webm"), "mp3" to setOf("mp3"), "aac" to setOf("aac", "m4a"),
        "ogg" to setOf("ogg", "oga", "ogv", "opus"), "wav" to setOf("wav"), "jpg" to setOf("jpg", "jpeg", "jfif", "jpe"),
        "png" to setOf("png"), "gif" to setOf("gif"), "webp" to setOf("webp"), "heic" to setOf("heic", "heif", "avif"),
        "pdf" to setOf("pdf"), "zip" to setOf("zip", "jar", "cbz"), "apk" to setOf("apk", "apks"), "xapk" to setOf("xapk"),
        "rar" to setOf("rar", "cbr"), "7z" to setOf("7z"), "gz" to setOf("gz", "tgz"), "avi" to setOf("avi"),
        "docx" to setOf("docx", "docm"), "xlsx" to setOf("xlsx", "xlsm"), "pptx" to setOf("pptx", "pptm"),
        "epub" to setOf("epub"), "odt" to setOf("odt", "ods", "odp"),
    )

    private fun ascii(b: ByteArray, from: Int, len: Int): String =
        if (b.size < from + len) "" else String(b, from, len, Charsets.ISO_8859_1)

    private fun starts(b: ByteArray, vararg sig: Int) = b.size >= sig.size && sig.indices.all { (b[it].toInt() and 0xFF) == sig[it] }

    /**
     * Type from the first bytes ([head], 64 are enough). For ZIP files [zipNames] lists the entry names, so an
     * APK (AndroidManifest.xml), XAPK (manifest.json + .apk inside) or Office/EPUB file is told apart from a plain ZIP.
     */
    fun sniff(head: ByteArray, zipNames: (() -> List<String>)? = null): Kind? {
        val b = head
        return when {
            ascii(b, 0, 4) == "%PDF" -> Kind("pdf", "application/pdf")
            starts(b, 0x50, 0x4B, 0x03, 0x04) || starts(b, 0x50, 0x4B, 0x05, 0x06) -> zipKind(runCatching { zipNames?.invoke() }.getOrNull().orEmpty())
            ascii(b, 4, 4) == "ftyp" -> when (ascii(b, 8, 4).lowercase(Locale.ROOT)) {
                "m4a ", "m4b ", "m4p " -> Kind("m4a", "audio/mp4")
                "qt  " -> Kind("mov", "video/quicktime")
                "heic", "heix", "mif1", "msf1", "hevc" -> Kind("heic", "image/heic")
                "avif" -> Kind("heic", "image/avif")
                "3gp4", "3gp5", "3gp6", "3g2a" -> Kind("mp4", "video/3gpp")
                else -> Kind("mp4", "video/mp4")
            }
            starts(b, 0x1A, 0x45, 0xDF, 0xA3) ->
                if (String(b, Charsets.ISO_8859_1).contains("webm")) Kind("webm", "video/webm") else Kind("mkv", "video/x-matroska")
            ascii(b, 0, 3) == "ID3" -> Kind("mp3", "audio/mpeg")
            b.size >= 2 && (b[0].toInt() and 0xFF) == 0xFF && (b[1].toInt() and 0xF6) == 0xF0 -> Kind("aac", "audio/aac")
            b.size >= 2 && (b[0].toInt() and 0xFF) == 0xFF && (b[1].toInt() and 0xE0) == 0xE0 -> Kind("mp3", "audio/mpeg")
            ascii(b, 0, 4) == "OggS" -> Kind("ogg", "audio/ogg")
            ascii(b, 0, 4) == "RIFF" && ascii(b, 8, 4) == "WAVE" -> Kind("wav", "audio/wav")
            ascii(b, 0, 4) == "RIFF" && ascii(b, 8, 4) == "WEBP" -> Kind("webp", "image/webp")
            ascii(b, 0, 4) == "RIFF" && ascii(b, 8, 4) == "AVI " -> Kind("avi", "video/x-msvideo")
            starts(b, 0xFF, 0xD8, 0xFF) -> Kind("jpg", "image/jpeg")
            starts(b, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> Kind("png", "image/png")
            ascii(b, 0, 4) == "GIF8" -> Kind("gif", "image/gif")
            ascii(b, 0, 4) == "Rar!" -> Kind("rar", "application/vnd.rar")
            starts(b, 0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) -> Kind("7z", "application/x-7z-compressed")
            starts(b, 0x1F, 0x8B) -> Kind("gz", "application/gzip")
            else -> null
        }
    }

    private fun zipKind(names: List<String>): Kind {
        val lower = names.map { it.lowercase(Locale.ROOT) }
        return when {
            "androidmanifest.xml" in lower && lower.any { it.startsWith("classes") || it == "resources.arsc" || it.startsWith("res/") } ->
                Kind("apk", APK_MIME)
            "androidmanifest.xml" in lower -> Kind("apk", APK_MIME)
            "manifest.json" in lower && lower.any { it.endsWith(".apk") } -> Kind("xapk", XAPK_MIME)
            lower.any { it.startsWith("word/") } -> Kind("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
            lower.any { it.startsWith("xl/") } -> Kind("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
            lower.any { it.startsWith("ppt/") } -> Kind("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation")
            "mimetype" in lower && lower.any { it.startsWith("meta-inf/") } && lower.any { it.endsWith(".opf") } -> Kind("epub", "application/epub+zip")
            "mimetype" in lower && "content.xml" in lower -> Kind("odt", "application/vnd.oasis.opendocument.text")
            else -> Kind("zip", "application/zip")
        }
    }

    /** Type of a downloaded file on disk. */
    fun sniffFile(f: File): Kind? = runCatching {
        val head = f.inputStream().use { readHead(it) }
        sniff(head) { ZipFile(f).use { z -> z.entries().asSequence().map { it.name }.toList() } }
    }.getOrNull()

    /** Type of a file behind a stream opener (content:// uri); the stream is opened again to list ZIP entries. */
    fun sniffStream(open: () -> InputStream?): Kind? = runCatching {
        val head = open()?.use { readHead(it) } ?: return null
        sniff(head) { open()?.use { zipNames(it) }.orEmpty() }
    }.getOrNull()

    private fun readHead(inp: InputStream): ByteArray {
        val buf = ByteArray(64)
        var n = 0
        while (n < buf.size) {
            val r = inp.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return buf.copyOf(n)
    }

    /** Entry names of a ZIP stream (stops after 2000 entries). */
    private fun zipNames(inp: InputStream): List<String> {
        val names = mutableListOf<String>()
        ZipInputStream(inp).use { z ->
            while (names.size < 2000) names += (z.nextEntry ?: break).name
        }
        return names
    }

    fun extOf(name: String) = name.substringAfterLast('.', "").takeIf { name.contains('.') && it.length <= 8 && !it.contains(' ') && !it.all(Char::isDigit) }
        ?.lowercase(Locale.ROOT) ?: ""

    /** True when [name]'s extension is generic (.bin, .dat, none …) or does not match the real [kind]. */
    fun needsRename(name: String, kind: Kind): Boolean {
        val ext = extOf(name)
        if (ext in GENERIC) return true
        return ext !in (SAME[kind.ext] ?: setOf(kind.ext))
    }

    /** "uptodown-com.bin" + APK -> "uptodown-com.apk"; "video" + MP4 -> "video.mp4". */
    fun fixedName(name: String, kind: Kind): String {
        if (!needsRename(name, kind)) return name
        val ext = extOf(name)
        val base = if (ext.isEmpty()) name else name.substring(0, name.length - ext.length - 1)
        return "${base.ifBlank { "download" }}.${kind.ext}"
    }
}
