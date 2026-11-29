package com.swiftload.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * After the rename to VDM new downloads go to Download/VDM/…
 * Earlier downloads stay in Download/SwiftLoad/… or Download/VidSaver/… (and keep showing in the app)
 * unless the user agrees to move them. Moving only changes the folder of files the app itself saved
 * (Android 10+); the list entries keep working.
 */
object FolderMove {
    private val oldPrefixes = Storage.OLD_ROOTS.map { "${Environment.DIRECTORY_DOWNLOADS}/$it/" }
    private val newPrefix = "${Environment.DIRECTORY_DOWNLOADS}/${Storage.ROOT}/"

    /** (uri, current relative path) of finished downloads that are still in an old folder. */
    suspend fun oldFiles(context: Context): List<Pair<Uri, String>> = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < 29) return@withContext emptyList()
        DownloadStore.items.value
            .filter { it.status == Status.DONE && it.fileUri != null }
            .mapNotNull { item ->
                val uri = Uri.parse(item.fileUri)
                if (uri.authority != MediaStore.AUTHORITY) return@mapNotNull null
                runCatching {
                    context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)
                        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                }.getOrNull()?.takeIf { p -> oldPrefixes.any { p.startsWith(it, ignoreCase = true) } }?.let { uri to it }
            }
    }

    /** Moves the files; returns how many were moved. */
    suspend fun move(context: Context, files: List<Pair<Uri, String>>): Int = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < 29) return@withContext 0
        files.count { (uri, path) ->
            val old = oldPrefixes.first { path.startsWith(it, ignoreCase = true) }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.RELATIVE_PATH, newPrefix + path.substring(old.length))
            }
            runCatching { context.contentResolver.update(uri, values, null, null) > 0 }.getOrDefault(false)
        }
    }
}
