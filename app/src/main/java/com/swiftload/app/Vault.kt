package com.swiftload.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.lingala.zip4j.io.inputstream.ZipInputStream
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The vault's tabs. Decided by MIME type; any file type can be stored ("Other"). */
enum class VaultType(val label: String) {
    PHOTOS("Photos"), VIDEOS("Videos"), AUDIO("Audio"), DOCUMENTS("Documents"), OTHER("Other");

    companion object {
        private val DOC_MIMES = setOf(
            "application/pdf", "application/rtf", "application/msword", "application/vnd.ms-excel",
            "application/vnd.ms-powerpoint", "application/epub+zip", "application/json", "application/xml",
        )

        /** image/ -> Photos, video/ -> Videos, audio/ -> Audio, pdf / office / text -> Documents, else Other. */
        fun of(mime: String?, name: String = ""): VaultType {
            val m = (mime?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
                ?: Detector.mimeFromExt(name.substringAfterLast('.', "").lowercase(Locale.ROOT)) ?: "").lowercase(Locale.ROOT)
            return when {
                m.startsWith("image/") -> PHOTOS
                m.startsWith("video/") -> VIDEOS
                m.startsWith("audio/") -> AUDIO
                m.startsWith("text/") || m in DOC_MIMES ||
                    m.startsWith("application/vnd.openxmlformats-officedocument") ||
                    m.startsWith("application/vnd.oasis.opendocument") || m.startsWith("application/vnd.ms-") -> DOCUMENTS
                else -> OTHER
            }
        }

        fun categoryOf(t: VaultType, fallback: Category) = when (t) {
            PHOTOS -> Category.IMAGE; VIDEOS -> Category.VIDEO; AUDIO -> Category.AUDIO; DOCUMENTS -> Category.DOCUMENT
            OTHER -> if (fallback == Category.ARCHIVE || fallback == Category.APP) fallback else Category.OTHER
        }
    }
}

/** One file in the Private vault. */
data class VaultItem(
    val id: String,
    val name: String,
    val mime: String,
    val category: Category,
    val size: Long,
    val addedAt: Long,
    /** Album id ("" = in no album). An item is in at most one album. */
    val album: String = "",
    val durationMs: Long = -1,
    val hasThumb: Boolean = false,
    /** Public folder it came from ("DCIM/Camera", "Download/VDM/Video"); "Move out" puts it back there. */
    val origin: String = "",
) {
    val type: VaultType get() = VaultType.of(mime, name)
    val isVideo get() = type == VaultType.VIDEOS
    val isAudio get() = type == VaultType.AUDIO
    val isImage get() = type == VaultType.PHOTOS
    val isPdf get() = mime.equals("application/pdf", true) || name.endsWith(".pdf", true)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("mime", mime); put("category", category.name)
        put("size", size); put("addedAt", addedAt); put("album", album)
        put("durationMs", durationMs); put("hasThumb", hasThumb); put("origin", origin)
    }

    companion object {
        fun fromJson(o: JSONObject) = VaultItem(
            id = o.getString("id"), name = o.getString("name"), mime = o.optString("mime", "application/octet-stream"),
            category = runCatching { Category.valueOf(o.getString("category")) }.getOrDefault(Category.OTHER),
            size = o.optLong("size", -1), addedAt = o.optLong("addedAt"),
            // v3.0.0 stored a folder NAME in "folder"; it is turned into an album id when the index loads
            album = o.optString("album", o.optString("folder")),
            durationMs = o.optLong("durationMs", -1), hasThumb = o.optBoolean("hasThumb"), origin = o.optString("origin"),
        )
    }
}

/** An album in the vault (stored only in the encrypted index). [cover] = item id, null = newest item. */
data class VaultAlbum(val id: String, val name: String, val createdAt: Long, val cover: String? = null) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("createdAt", createdAt).put("cover", cover ?: "")

    companion object {
        fun fromJson(o: JSONObject) = VaultAlbum(
            o.getString("id"), o.getString("name"), o.optLong("createdAt"), o.optString("cover").ifEmpty { null },
        )
    }
}

/**
 * Private vault storage. Everything lives in the app's private storage (filesDir/vault), so it never shows up
 * in Gallery, Files or other apps, and everything is encrypted (see [VaultCrypto]):
 *
 *   vault/key.bin          the vault's AES-256 data key, wrapped (AES-GCM) by a non-exportable Android Keystore key
 *   vault/index.enc        encrypted list of files and albums (names are private too)
 *   vault/files/<id>.enc   encrypted files
 *   vault/thumbs/<id>.enc  encrypted thumbnails for the grid
 *
 * Opening the vault in the UI needs the PIN ([VaultLock]); adding files ("Move to Private", "Download to
 * Private") does not, because nothing is revealed by adding.
 */
object Vault {
    private const val KEYSTORE_ALIAS = "vdm_vault_master"
    private val mutex = Mutex()

    private val _items = MutableStateFlow<List<VaultItem>>(emptyList())
    val items: StateFlow<List<VaultItem>> = _items
    private val _albums = MutableStateFlow<List<VaultAlbum>>(emptyList())
    val albums: StateFlow<List<VaultAlbum>> = _albums
    @Volatile private var loaded = false
    @Volatile private var dataKey: SecretKey? = null

    /** Decrypted thumbnails in memory only (cleared when the vault locks). */
    val thumbCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun dir(c: Context) = File(c.filesDir, "vault").apply { mkdirs() }
    fun fileOf(c: Context, id: String) = File(dir(c), "files/$id.enc")
    private fun thumbOf(c: Context, id: String) = File(dir(c), "thumbs/$id.enc")
    /** Decrypted copies for Share / Open with / PDF viewer; wiped on lock, on app start and after use. */
    fun tempDir(c: Context) = File(c.cacheDir, "vault_tmp").apply { mkdirs() }

    // ---------------------------------------------------------------- keys

    @Synchronized
    fun key(c: Context): SecretKey {
        dataKey?.let { return it }
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val master = (ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey) ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(
                    KeyGenParameterSpec.Builder(KEYSTORE_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build()
                )
            }.generateKey()
        val wrapped = File(dir(c), "key.bin")
        val key = if (wrapped.exists()) {
            val data = wrapped.readBytes()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, master, GCMParameterSpec(128, data, 0, 12))
            SecretKeySpec(cipher.doFinal(data, 12, data.size - 12), "AES")
        } else {
            val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, master) // Keystore picks the IV
            val tmp = File(dir(c), "key.bin.tmp")
            tmp.writeBytes(cipher.iv + cipher.doFinal(raw))
            if (!tmp.renameTo(wrapped)) throw IOException("Could not save the vault key")
            SecretKeySpec(raw, "AES")
        }
        dataKey = key
        return key
    }

    /** Called when the vault locks: forget decrypted data in memory and wipe temp copies. */
    fun forgetSecrets(c: Context) {
        thumbCache.evictAll()
        wipeTemp(c)
    }

    fun wipeTemp(c: Context) {
        runCatching { File(c.cacheDir, "vault_tmp").deleteRecursively() }
    }

    // ---------------------------------------------------------------- index

    suspend fun load(c: Context) = withContext(Dispatchers.IO) {
        mutex.withLock { loadLocked(c) }
    }

    private fun loadLocked(c: Context) {
        if (loaded) return
        val f = File(dir(c), "index.enc")
        if (f.exists()) {
            val o = JSONObject(String(VaultCrypto.Reader(f, key(c)).inputStream().use { it.readBytes() }))
            val (items, albums) = parseIndex(o)
            _items.value = items.filter { fileOf(c, it.id).exists() }
            _albums.value = albums
        }
        loaded = true
    }

    /** Items + albums from an index or backup; converts v3.0.0 "folders" (names) into albums. */
    private fun parseIndex(o: JSONObject): Pair<List<VaultItem>, List<VaultAlbum>> {
        val arr = o.optJSONArray("items") ?: JSONArray()
        var items = (0 until arr.length()).map { VaultItem.fromJson(arr.getJSONObject(it)) }
        val albums = mutableListOf<VaultAlbum>()
        o.optJSONArray("albums")?.let { a -> (0 until a.length()).forEach { albums += VaultAlbum.fromJson(a.getJSONObject(it)) } }
        val oldFolders = o.optJSONArray("folders")
        if (oldFolders != null && o.optJSONArray("albums") == null) {
            val byName = (0 until oldFolders.length()).map { oldFolders.getString(it) }.associateWith {
                VaultAlbum(UUID.randomUUID().toString(), it, System.currentTimeMillis())
            }
            albums += byName.values
            items = items.map { i -> if (i.album.isNotEmpty()) i.copy(album = byName[i.album]?.id ?: "") else i }
        }
        val ids = albums.map { it.id }.toSet()
        items = items.map { if (it.album.isNotEmpty() && it.album !in ids) it.copy(album = "") else it }
        return items to albums
    }

    private fun indexJson(items: List<VaultItem>, albums: List<VaultAlbum>) = JSONObject()
        .put("items", JSONArray().apply { items.forEach { put(it.toJson()) } })
        .put("albums", JSONArray().apply { albums.forEach { put(it.toJson()) } })

    private fun saveLocked(c: Context) {
        val tmp = File(dir(c), "index.enc.tmp")
        VaultCrypto.encrypt(tmp.outputStream(), key(c)).use { it.write(indexJson(_items.value, _albums.value).toString().toByteArray()) }
        if (!tmp.renameTo(File(dir(c), "index.enc"))) throw IOException("Could not save the vault")
    }

    private suspend fun edit(c: Context, block: () -> Unit) = withContext(Dispatchers.IO) {
        mutex.withLock { loadLocked(c); block(); saveLocked(c) }
    }

    // ---------------------------------------------------------------- adding

    /**
     * Encrypts [input] into the vault and checks the encrypted copy (size + it decrypts) before it is listed.
     * [expectedSize] (if known) must match. [thumbSource] is the plain File / content Uri used for the
     * thumbnail (read before the original is removed). Throws if the copy is not right (nothing is kept then).
     */
    suspend fun add(
        c: Context, input: () -> InputStream, name: String, mime: String, category: Category,
        thumbSource: Any? = null, expectedSize: Long = -1, origin: String = "", album: String = "",
    ): VaultItem = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val dest = fileOf(c, id).apply { parentFile?.mkdirs() }
        var size = 0L
        try {
            VaultCrypto.encrypt(dest.outputStream(), key(c)).use { out ->
                input().use { inp ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n); size += n
                    }
                }
            }
            if (expectedSize >= 0 && size != expectedSize) throw IOException("Copy incomplete ($size of $expectedSize bytes)")
            if (!verify(c, dest, size)) throw IOException("The encrypted copy could not be checked")
        } catch (e: Throwable) {
            dest.delete(); throw e
        }
        val (thumb, duration) = runCatching { makeThumb(c, thumbSource, VaultType.of(mime, name)) }.getOrDefault(null to -1L)
        if (thumb != null) {
            val t = thumbOf(c, id).apply { parentFile?.mkdirs() }
            val bos = ByteArrayOutputStream()
            thumb.compress(Bitmap.CompressFormat.JPEG, 82, bos)
            VaultCrypto.encrypt(t.outputStream(), key(c)).use { it.write(bos.toByteArray()) }
        }
        val item = VaultItem(id, name, mime, category, size, System.currentTimeMillis(), album, duration, thumb != null, origin)
        edit(c) { _items.value = listOf(item) + _items.value }
        item
    }

    /** Decrypts the whole encrypted file once (every chunk is authenticated) and compares the size. */
    private fun verify(c: Context, f: File, size: Long): Boolean = runCatching {
        VaultCrypto.Reader(f, key(c)).use { r ->
            if (r.size != size) return false
            var pos = 0L
            var i = 0L
            while (pos < r.size) { pos += r.chunk(i++).size }
            pos == size
        }
    }.getOrDefault(false)

    suspend fun addFile(c: Context, file: File, name: String, mime: String, category: Category, origin: String = ""): VaultItem =
        add(c, { file.inputStream() }, name, mime, category, thumbSource = file, expectedSize = file.length(), origin = origin)

    suspend fun addUri(c: Context, uri: Uri, name: String, mime: String, category: Category, origin: String = ""): VaultItem =
        add(c, { c.contentResolver.openInputStream(uri) ?: throw IOException("Cannot read $name") }, name, mime, category,
            thumbSource = uri, expectedSize = sizeOf(c, uri), origin = origin)

    /** Size reported by the provider, -1 if unknown. */
    fun sizeOf(c: Context, uri: Uri): Long = runCatching {
        c.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cur ->
            if (cur.moveToFirst() && !cur.isNull(0)) cur.getLong(0) else -1L
        }
    }.getOrNull() ?: -1L

    private const val THUMB = 360

    /** Thumbnail + duration made from the PLAIN source before it is deleted. */
    private fun makeThumb(c: Context, src: Any?, type: VaultType): Pair<Bitmap?, Long> {
        if (src == null) return null to -1
        return when (type) {
            VaultType.PHOTOS -> decodeImage(c, src, THUMB) to -1L
            VaultType.VIDEOS, VaultType.AUDIO -> {
                val r = MediaMetadataRetriever()
                try {
                    when (src) { is File -> r.setDataSource(src.absolutePath); is Uri -> r.setDataSource(c, src) }
                    val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1
                    val bmp = if (type == VaultType.VIDEOS) {
                        if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMB, THUMB)
                        else r.frameAtTime?.let { scale(it, THUMB) }
                    } else r.embeddedPicture?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.let { scale(it, THUMB) }
                    bmp to dur
                } finally { runCatching { r.release() } }
            }
            VaultType.DOCUMENTS -> pdfThumb(c, src) to -1L
            else -> null to -1L
        }
    }

    /** First page of a PDF as a small picture. */
    private fun pdfThumb(c: Context, src: Any): Bitmap? = runCatching {
        val pfd = when (src) {
            is File -> android.os.ParcelFileDescriptor.open(src, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            is Uri -> c.contentResolver.openFileDescriptor(src, "r")
            else -> null
        } ?: return null
        pfd.use {
            android.graphics.pdf.PdfRenderer(it).use { r ->
                r.openPage(0).use { p ->
                    val s = THUMB.toFloat() / maxOf(p.width, p.height)
                    val bmp = Bitmap.createBitmap((p.width * s).toInt().coerceAtLeast(1), (p.height * s).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(android.graphics.Color.WHITE)
                    p.render(bmp, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp
                }
            }
        }
    }.getOrNull()

    private fun scale(b: Bitmap, max: Int): Bitmap {
        val s = max.toFloat() / maxOf(b.width, b.height)
        return if (s >= 1f) b else Bitmap.createScaledBitmap(b, (b.width * s).toInt().coerceAtLeast(1), (b.height * s).toInt().coerceAtLeast(1), true)
    }

    /** Decodes an image from a File, Uri or ByteArray, at most [max] px on its long side (EXIF rotation applied on 9+). */
    fun decodeImage(c: Context, src: Any, max: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= 28) {
            val source = when (src) {
                is File -> ImageDecoder.createSource(src)
                is Uri -> ImageDecoder.createSource(c.contentResolver, src)
                is ByteArray -> ImageDecoder.createSource(java.nio.ByteBuffer.wrap(src))
                else -> return null
            }
            return runCatching {
                ImageDecoder.decodeBitmap(source) { d, info, _ ->
                    val s = max.toFloat() / maxOf(info.size.width, info.size.height)
                    if (s < 1f) d.setTargetSize((info.size.width * s).toInt().coerceAtLeast(1), (info.size.height * s).toInt().coerceAtLeast(1))
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }.getOrNull()
        }
        fun open(): InputStream? = when (src) {
            is File -> src.inputStream(); is Uri -> c.contentResolver.openInputStream(src)
            is ByteArray -> src.inputStream(); else -> null
        }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, o) }
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= max) sample *= 2
        return open()?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }?.let { scale(it, max) }
    }

    // ---------------------------------------------------------------- reading

    fun reader(c: Context, item: VaultItem) = VaultCrypto.Reader(fileOf(c, item.id), key(c))

    suspend fun thumb(c: Context, item: VaultItem): Bitmap? = withContext(Dispatchers.IO) {
        thumbCache.get(item.id)?.let { return@withContext it }
        if (!item.hasThumb) return@withContext null
        val f = thumbOf(c, item.id)
        if (!f.exists()) return@withContext null
        val bytes = runCatching { VaultCrypto.Reader(f, key(c)).inputStream().use { it.readBytes() } }.getOrNull() ?: return@withContext null
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { thumbCache.put(item.id, it) }
    }

    /** Full-size picture for the photo viewer (decrypted in memory only). */
    suspend fun image(c: Context, item: VaultItem, max: Int): Bitmap? = withContext(Dispatchers.IO) {
        val bytes = reader(c, item).inputStream().use { it.readBytes() }
        decodeImage(c, bytes, max)
    }

    /** Decrypted copy in the temp folder (for Share / Open with / the PDF viewer). */
    suspend fun decryptToTemp(c: Context, item: VaultItem): File = withContext(Dispatchers.IO) {
        val out = File(File(tempDir(c), item.id).apply { mkdirs() }, Storage.sanitize(item.name))
        reader(c, item).inputStream().use { inp -> out.outputStream().use { inp.copyTo(it, 1 shl 16) } }
        out
    }

    // ---------------------------------------------------------------- changing

    suspend fun delete(c: Context, ids: Collection<String>) = edit(c) {
        ids.forEach { fileOf(c, it).delete(); thumbOf(c, it).delete(); thumbCache.remove(it) }
        _items.value = _items.value.filterNot { it.id in ids }
        _albums.value = _albums.value.map { if (it.cover in ids) it.copy(cover = null) else it }
    }

    // ---------------------------------------------------------------- albums

    suspend fun createAlbum(c: Context, name: String): VaultAlbum {
        val a = VaultAlbum(UUID.randomUUID().toString(), name, System.currentTimeMillis())
        edit(c) { _albums.value = _albums.value + a }
        return a
    }

    suspend fun renameAlbum(c: Context, id: String, name: String) = edit(c) {
        _albums.value = _albums.value.map { if (it.id == id) it.copy(name = name) else it }
    }

    suspend fun setCover(c: Context, albumId: String, itemId: String) = edit(c) {
        _albums.value = _albums.value.map { if (it.id == albumId) it.copy(cover = itemId) else it }
    }

    /** Puts items into an album ("" = remove from their album). An item is in one album at most. */
    suspend fun setAlbum(c: Context, ids: Collection<String>, albumId: String) = edit(c) {
        _items.value = _items.value.map { if (it.id in ids) it.copy(album = albumId) else it }
    }

    /** Deletes the album; its files are deleted too ([deleteFiles]) or go back to "All". */
    suspend fun deleteAlbum(c: Context, id: String, deleteFiles: Boolean) = edit(c) {
        val inside = _items.value.filter { it.album == id }.map { it.id }.toSet()
        if (deleteFiles) {
            inside.forEach { fileOf(c, it).delete(); thumbOf(c, it).delete(); thumbCache.remove(it) }
            _items.value = _items.value.filterNot { it.id in inside }
        } else {
            _items.value = _items.value.map { if (it.id in inside) it.copy(album = "") else it }
        }
        _albums.value = _albums.value.filterNot { it.id == id }
    }

    /** Cover item of an album: the chosen one, else the newest item in it. */
    fun coverOf(album: VaultAlbum): VaultItem? {
        val inAlbum = _items.value.filter { it.album == album.id }
        return inAlbum.firstOrNull { it.id == album.cover } ?: inAlbum.filter { it.hasThumb }.maxByOrNull { it.addedAt }
    }

    // ---------------------------------------------------------------- move out

    /** Where "Move out" puts a file: its original folder, else Pictures/VDM, Movies/VDM or Download/VDM/<type>. */
    fun moveOutDir(item: VaultItem): String = item.origin.ifEmpty {
        when (item.type) {
            VaultType.PHOTOS -> "${Environment.DIRECTORY_PICTURES}/${Storage.ROOT}"
            VaultType.VIDEOS -> "${Environment.DIRECTORY_MOVIES}/${Storage.ROOT}"
            else -> "${Environment.DIRECTORY_DOWNLOADS}/${Storage.ROOT}/${item.category.folder}"
        }
    }

    /** "Move out": decrypts back to its folder (Gallery / Files see it again) and removes it from the vault. */
    suspend fun moveOut(c: Context, item: VaultItem): Uri = withContext(Dispatchers.IO) {
        val tmp = File(Storage.tempDir(c, "vault-" + item.id), Storage.sanitize(item.name))
        reader(c, item).inputStream().use { inp -> tmp.outputStream().use { inp.copyTo(it, 1 shl 16) } }
        val dir = moveOutDir(item)
        val uri = try {
            Storage.publishTo(c, tmp, item.name, item.mime, dir, item.category)
        } finally { tmp.parentFile?.deleteRecursively() }
        // A VDM download goes back into the Play tab too
        if (dir.startsWith("${Environment.DIRECTORY_DOWNLOADS}/${Storage.ROOT}")) {
            val media = item.category == Category.VIDEO || item.category == Category.AUDIO
            DownloadStore.add(
                DownloadItem(
                    url = "", title = if (media) item.name.substringBeforeLast('.') else item.name,
                    mode = if (item.category == Category.VIDEO) Mode.VIDEO else if (item.category == Category.AUDIO) Mode.AUDIO_MP3 else Mode.FILE,
                    category = item.category, status = Status.DONE, progress = 100, sizeBytes = item.size,
                    fileUri = uri.toString(), mime = item.mime, durationMs = item.durationMs,
                    thumbnailUrl = if (item.category == Category.IMAGE) uri.toString() else null,
                )
            )
        }
        delete(c, listOf(item.id))
        uri
    }

    // ---------------------------------------------------------------- backup

    private fun zipParams(name: String, size: Long) = ZipParameters().apply {
        fileNameInZip = name
        isEncryptFiles = true
        encryptionMethod = EncryptionMethod.AES
        aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
        compressionMethod = CompressionMethod.STORE  // videos and photos are already compressed
        entrySize = size
    }

    /** Writes a password-protected (AES-256) .zip with all files, thumbnails, types and albums. */
    suspend fun backup(c: Context, out: java.io.OutputStream, password: CharArray, onProgress: (Int, Int) -> Unit) =
        withContext(Dispatchers.IO) {
            load(c)
            val all = _items.value
            ZipOutputStream(out, password).use { zip ->
                val index = indexJson(all, _albums.value).put("format", "vdm-vault-backup-2").toString().toByteArray()
                zip.putNextEntry(zipParams("vdm-vault.json", index.size.toLong()))
                zip.write(index)
                zip.closeEntry()
                all.forEachIndexed { i, item ->
                    onProgress(i, all.size)
                    reader(c, item).use { r ->
                        zip.putNextEntry(zipParams("files/${item.id}", r.size))
                        r.inputStream().copyTo(zip, 1 shl 16)
                        zip.closeEntry()
                    }
                    val t = thumbOf(c, item.id)
                    if (item.hasThumb && t.exists()) {
                        val bytes = VaultCrypto.Reader(t, key(c)).inputStream().use { it.readBytes() }
                        zip.putNextEntry(zipParams("thumbs/${item.id}", bytes.size.toLong()))
                        zip.write(bytes)
                        zip.closeEntry()
                    }
                }
                onProgress(all.size, all.size)
            }
        }

    class WrongPasswordException : IOException("Wrong password or not a VDM backup")

    /** Adds the files and albums of a backup .zip to the vault (existing files are kept). Returns how many were restored. */
    suspend fun restore(c: Context, input: InputStream, password: CharArray, onProgress: (Int) -> Unit): Int =
        withContext(Dispatchers.IO) {
            load(c)
            var meta: Map<String, VaultItem> = emptyMap()
            var albums: List<VaultAlbum> = emptyList()
            val restored = mutableListOf<VaultItem>()
            val newIds = mutableMapOf<String, String>()
            try {
                ZipInputStream(input, password).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val name = entry.fileName
                        when {
                            name == "vdm-vault.json" -> {
                                val (items, a) = parseIndex(JSONObject(String(zip.readBytes())))
                                meta = items.associateBy { it.id }
                                albums = a
                            }
                            name.startsWith("files/") -> {
                                val old = name.removePrefix("files/")
                                val m = meta[old] ?: continue
                                val id = UUID.randomUUID().toString()
                                val dest = fileOf(c, id).apply { parentFile?.mkdirs() }
                                VaultCrypto.encrypt(dest.outputStream(), key(c)).use { zip.copyTo(it, 1 shl 16) }
                                newIds[old] = id
                                restored += m.copy(id = id, hasThumb = false)
                                onProgress(restored.size)
                            }
                            name.startsWith("thumbs/") -> {
                                val id = newIds[name.removePrefix("thumbs/")] ?: continue
                                val t = thumbOf(c, id).apply { parentFile?.mkdirs() }
                                VaultCrypto.encrypt(t.outputStream(), key(c)).use { zip.copyTo(it, 1 shl 16) }
                                val i = restored.indexOfFirst { it.id == id }
                                if (i >= 0) restored[i] = restored[i].copy(hasThumb = true)
                            }
                        }
                    }
                }
            } catch (e: net.lingala.zip4j.exception.ZipException) {
                restored.forEach { fileOf(c, it.id).delete(); thumbOf(c, it.id).delete() }
                if (e.type == net.lingala.zip4j.exception.ZipException.Type.WRONG_PASSWORD) throw WrongPasswordException()
                throw e
            }
            if (meta.isEmpty() && restored.isEmpty()) throw WrongPasswordException()
            edit(c) {
                // Same album id already here -> merge into it; covers point to the new item ids
                val have = _albums.value.map { it.id }.toSet()
                _albums.value = _albums.value + albums.filter { it.id !in have }.map { a -> a.copy(cover = a.cover?.let { newIds[it] }) }
                _items.value = restored + _items.value
            }
            restored.size
        }
}
