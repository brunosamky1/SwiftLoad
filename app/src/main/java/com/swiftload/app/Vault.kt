package com.swiftload.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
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
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** One file in the Private vault. */
data class VaultItem(
    val id: String,
    val name: String,
    val mime: String,
    val category: Category,
    val size: Long,
    val addedAt: Long,
    val folder: String = "",
    val durationMs: Long = -1,
    val hasThumb: Boolean = false,
) {
    val isVideo get() = category == Category.VIDEO
    val isAudio get() = category == Category.AUDIO
    val isImage get() = category == Category.IMAGE

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("mime", mime); put("category", category.name)
        put("size", size); put("addedAt", addedAt); put("folder", folder)
        put("durationMs", durationMs); put("hasThumb", hasThumb)
    }

    companion object {
        fun fromJson(o: JSONObject) = VaultItem(
            id = o.getString("id"), name = o.getString("name"), mime = o.optString("mime", "application/octet-stream"),
            category = runCatching { Category.valueOf(o.getString("category")) }.getOrDefault(Category.OTHER),
            size = o.optLong("size", -1), addedAt = o.optLong("addedAt"), folder = o.optString("folder"),
            durationMs = o.optLong("durationMs", -1), hasThumb = o.optBoolean("hasThumb"),
        )
    }
}

/**
 * Private vault storage. Everything lives in the app's private storage (filesDir/vault), so it never shows up
 * in Gallery, Files or other apps, and everything is encrypted (see [VaultCrypto]):
 *
 *   vault/key.bin          the vault's AES-256 data key, wrapped (AES-GCM) by a non-exportable Android Keystore key
 *   vault/index.enc        encrypted list of files and folders (names are private too)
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
    private val _folders = MutableStateFlow<List<String>>(emptyList())
    val folders: StateFlow<List<String>> = _folders
    @Volatile private var loaded = false
    @Volatile private var dataKey: SecretKey? = null

    /** Decrypted thumbnails in memory only (cleared when the vault locks). */
    val thumbCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun dir(c: Context) = File(c.filesDir, "vault").apply { mkdirs() }
    fun fileOf(c: Context, id: String) = File(dir(c), "files/$id.enc")
    private fun thumbOf(c: Context, id: String) = File(dir(c), "thumbs/$id.enc")
    /** Decrypted copies for Share / Open with; wiped on lock, on app start and after sharing. */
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
            val arr = o.optJSONArray("items") ?: JSONArray()
            _items.value = (0 until arr.length()).map { VaultItem.fromJson(arr.getJSONObject(it)) }
                .filter { fileOf(c, it.id).exists() }
            val fa = o.optJSONArray("folders") ?: JSONArray()
            _folders.value = (0 until fa.length()).map { fa.getString(it) }
        }
        loaded = true
    }

    private fun saveLocked(c: Context) {
        val o = JSONObject()
            .put("items", JSONArray().apply { _items.value.forEach { put(it.toJson()) } })
            .put("folders", JSONArray().apply { _folders.value.forEach { put(it) } })
        val tmp = File(dir(c), "index.enc.tmp")
        VaultCrypto.encrypt(tmp.outputStream(), key(c)).use { it.write(o.toString().toByteArray()) }
        if (!tmp.renameTo(File(dir(c), "index.enc"))) throw IOException("Could not save the vault")
    }

    private suspend fun edit(c: Context, block: () -> Unit) = withContext(Dispatchers.IO) {
        mutex.withLock { loadLocked(c); block(); saveLocked(c) }
    }

    // ---------------------------------------------------------------- adding

    /**
     * Encrypts [input] into the vault. [thumbSource] is the plain file / content Uri used to make a thumbnail
     * (read before the original is deleted).
     */
    suspend fun add(
        c: Context, input: () -> InputStream, name: String, mime: String, category: Category,
        thumbSource: Any? = null, folder: String = "",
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
        } catch (e: Throwable) {
            dest.delete(); throw e
        }
        val (thumb, duration) = runCatching { makeThumb(c, thumbSource, category) }.getOrDefault(null to -1L)
        if (thumb != null) {
            val t = thumbOf(c, id).apply { parentFile?.mkdirs() }
            val bos = ByteArrayOutputStream()
            thumb.compress(Bitmap.CompressFormat.JPEG, 82, bos)
            VaultCrypto.encrypt(t.outputStream(), key(c)).use { it.write(bos.toByteArray()) }
        }
        val item = VaultItem(id, name, mime, category, size, System.currentTimeMillis(), folder, duration, thumb != null)
        edit(c) { _items.value = listOf(item) + _items.value }
        item
    }

    suspend fun addFile(c: Context, file: File, name: String, mime: String, category: Category): VaultItem =
        add(c, { file.inputStream() }, name, mime, category, thumbSource = file)

    suspend fun addUri(c: Context, uri: Uri, name: String, mime: String, category: Category): VaultItem =
        add(c, { c.contentResolver.openInputStream(uri) ?: throw IOException("Cannot read $name") }, name, mime, category, thumbSource = uri)

    private const val THUMB = 360

    /** Thumbnail + duration made from the PLAIN source before it is deleted. */
    private fun makeThumb(c: Context, src: Any?, category: Category): Pair<Bitmap?, Long> {
        if (src == null) return null to -1
        return when (category) {
            Category.IMAGE -> decodeImage(c, src, THUMB) to -1L
            Category.VIDEO, Category.AUDIO -> {
                val r = MediaMetadataRetriever()
                try {
                    when (src) { is File -> r.setDataSource(src.absolutePath); is Uri -> r.setDataSource(c, src) }
                    val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1
                    val bmp = if (category == Category.VIDEO) {
                        if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMB, THUMB)
                        else r.frameAtTime?.let { scale(it, THUMB) }
                    } else r.embeddedPicture?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.let { scale(it, THUMB) }
                    bmp to dur
                } finally { runCatching { r.release() } }
            }
            else -> null to -1L
        }
    }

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

    /** Decrypted copy in the temp folder (for Share / Open with). */
    suspend fun decryptToTemp(c: Context, item: VaultItem): File = withContext(Dispatchers.IO) {
        val out = File(File(tempDir(c), item.id).apply { mkdirs() }, Storage.sanitize(item.name))
        reader(c, item).inputStream().use { inp -> out.outputStream().use { inp.copyTo(it, 1 shl 16) } }
        out
    }

    // ---------------------------------------------------------------- changing

    suspend fun delete(c: Context, ids: Collection<String>) = edit(c) {
        ids.forEach { fileOf(c, it).delete(); thumbOf(c, it).delete(); thumbCache.remove(it) }
        _items.value = _items.value.filterNot { it.id in ids }
    }

    suspend fun moveToFolder(c: Context, ids: Collection<String>, folder: String) = edit(c) {
        if (folder.isNotEmpty() && folder !in _folders.value) _folders.value = _folders.value + folder
        _items.value = _items.value.map { if (it.id in ids) it.copy(folder = folder) else it }
    }

    suspend fun createFolder(c: Context, name: String) = edit(c) {
        if (name !in _folders.value) _folders.value = (_folders.value + name).sorted()
    }

    suspend fun renameFolder(c: Context, old: String, new: String) = edit(c) {
        _folders.value = (_folders.value.filterNot { it == old || it == new } + new).sorted()
        _items.value = _items.value.map { if (it.folder == old) it.copy(folder = new) else it }
    }

    /** Deletes the folder only; its files move to the main view. */
    suspend fun deleteFolder(c: Context, name: String) = edit(c) {
        _folders.value = _folders.value - name
        _items.value = _items.value.map { if (it.folder == name) it.copy(folder = "") else it }
    }

    /** "Move out to Gallery": decrypts back to Download/VDM/<Category>/ and removes it from the vault. */
    suspend fun moveOut(c: Context, item: VaultItem): Uri = withContext(Dispatchers.IO) {
        val tmp = File(Storage.tempDir(c, "vault-" + item.id), Storage.sanitize(item.name))
        reader(c, item).inputStream().use { inp -> tmp.outputStream().use { inp.copyTo(it, 1 shl 16) } }
        val uri = try {
            Storage.publish(c, tmp, item.name, item.mime, item.category)
        } finally { tmp.parentFile?.deleteRecursively() }
        // Show it in the Play tab again
        DownloadStore.add(
            DownloadItem(
                url = "", title = item.name.let { if (item.category == Category.VIDEO || item.category == Category.AUDIO) it.substringBeforeLast('.') else it },
                mode = if (item.category == Category.VIDEO) Mode.VIDEO else if (item.category == Category.AUDIO) Mode.AUDIO_MP3 else Mode.FILE,
                category = item.category, status = Status.DONE, progress = 100, sizeBytes = item.size,
                fileUri = uri.toString(), mime = item.mime, durationMs = item.durationMs,
                thumbnailUrl = if (item.category == Category.IMAGE) uri.toString() else null,
            )
        )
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

    /** Writes a password-protected (AES-256) .zip with all files, thumbnails and the file list. */
    suspend fun backup(c: Context, out: java.io.OutputStream, password: CharArray, onProgress: (Int, Int) -> Unit) =
        withContext(Dispatchers.IO) {
            load(c)
            val all = _items.value
            ZipOutputStream(out, password).use { zip ->
                val index = JSONObject()
                    .put("format", "vdm-vault-backup-1")
                    .put("items", JSONArray().apply { all.forEach { put(it.toJson()) } })
                    .put("folders", JSONArray().apply { _folders.value.forEach { put(it) } })
                    .toString().toByteArray()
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

    /** Adds the files of a backup .zip to the vault (existing files are kept). Returns how many were restored. */
    suspend fun restore(c: Context, input: InputStream, password: CharArray, onProgress: (Int) -> Unit): Int =
        withContext(Dispatchers.IO) {
            load(c)
            var meta: Map<String, VaultItem> = emptyMap()
            var folders: List<String> = emptyList()
            val restored = mutableListOf<VaultItem>()
            val newIds = mutableMapOf<String, String>()
            try {
                ZipInputStream(input, password).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val name = entry.fileName
                        when {
                            name == "vdm-vault.json" -> {
                                val o = JSONObject(String(zip.readBytes()))
                                val arr = o.getJSONArray("items")
                                meta = (0 until arr.length()).map { VaultItem.fromJson(arr.getJSONObject(it)) }.associateBy { it.id }
                                val fa = o.optJSONArray("folders") ?: JSONArray()
                                folders = (0 until fa.length()).map { fa.getString(it) }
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
                _folders.value = (_folders.value + folders).distinct().sorted()
                _items.value = restored + _items.value
            }
            restored.size
        }
}
