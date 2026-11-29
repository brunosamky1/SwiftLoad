package com.swiftload.app

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File

/**
 * Moves a finished download from the app's private temp folder into the phone's public
 * Download/VDM/<Category>/ folder so it shows up in Files, Gallery and music players.
 */
object Storage {
    const val ROOT = "VDM"
    /** Folders used before the renames (SwiftLoad <= v2.0, VidSaver v2.1-2.2). */
    val OLD_ROOTS = listOf("SwiftLoad", "VidSaver")

    fun tempDir(context: Context, id: String): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "tmp/$id").apply { mkdirs() }

    fun publish(context: Context, src: File, displayName: String, mime: String, category: Category): Uri {
        val name = sanitize(displayName)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$ROOT/${category.folder}")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Could not create file in Downloads")
            try {
                resolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out, 1 shl 16) } }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            src.delete()
            uri
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "$ROOT/${category.folder}")
            dir.mkdirs()
            val dest = uniqueFile(dir, name)
            if (!src.renameTo(dest)) {
                src.copyTo(dest, overwrite = true); src.delete()
            }
            MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf(mime), null)
            FileProvider.getUriForFile(context, "${context.packageName}.files", dest)
        }
    }

    /**
     * Saves [src] into a public folder such as "DCIM/Camera", "Pictures/VDM", "Movies/VDM" or "Download/VDM/Music"
     * (used by the vault's "Move out"). Picks the MediaStore collection that allows that folder; if Android
     * refuses the folder, falls back to Download/VDM/<category>.
     */
    fun publishTo(context: Context, src: File, displayName: String, mime: String, relativeDir: String, category: Category): Uri {
        val dir = relativeDir.trim('/').ifEmpty { "${Environment.DIRECTORY_DOWNLOADS}/$ROOT/${category.folder}" }
        if (dir == "${Environment.DIRECTORY_DOWNLOADS}/$ROOT/${category.folder}") return publish(context, src, displayName, mime, category)
        val name = sanitize(displayName)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            val folder = File(Environment.getExternalStorageDirectory(), dir).apply { mkdirs() }
            val dest = uniqueFile(folder, name)
            if (!src.renameTo(dest)) { src.copyTo(dest, overwrite = true); src.delete() }
            MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf(mime), null)
            return FileProvider.getUriForFile(context, "${context.packageName}.files", dest)
        }
        val top = dir.substringBefore('/')
        val collection = when {
            mime.startsWith("image/") && top in setOf(Environment.DIRECTORY_DCIM, Environment.DIRECTORY_PICTURES) ->
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            mime.startsWith("video/") && top in setOf(Environment.DIRECTORY_DCIM, Environment.DIRECTORY_MOVIES, Environment.DIRECTORY_PICTURES) ->
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            mime.startsWith("audio/") && top in setOf(Environment.DIRECTORY_MUSIC, Environment.DIRECTORY_PODCASTS,
                Environment.DIRECTORY_RINGTONES, Environment.DIRECTORY_ALARMS, Environment.DIRECTORY_NOTIFICATIONS) ->
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            top == Environment.DIRECTORY_DOWNLOADS -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
            else -> return publish(context, src, displayName, mime, category)
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(collection, values) }.getOrNull()
            ?: return publish(context, src, displayName, mime, category)
        try {
            resolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out, 1 shl 16) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        src.delete()
        return uri
    }

    /** Public folder of a MediaStore item ("DCIM/Camera"), or null if unknown. */
    fun relativeDirOf(context: Context, uri: Uri): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || uri.authority != MediaStore.AUTHORITY) return null
        return runCatching {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()?.trim('/')?.ifEmpty { null }
    }

    fun openIntent(uri: Uri, mime: String?): Intent =
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime ?: "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun sanitize(name: String): String {
        val cleaned = name.replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_").trim().trim('.')
        return cleaned.ifEmpty { "download" }.take(150)
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.', "")
        var i = 1
        while (f.exists()) {
            f = File(dir, if (ext.isEmpty()) "$base ($i)" else "$base ($i).$ext")
            i++
        }
        return f
    }

    fun formatSize(bytes: Long): String = when {
        bytes < 0 -> ""
        bytes < 1024 -> "$bytes B"
        bytes < 1024L * 1024 -> "%.1f KB".format(bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
        else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
    }
}
