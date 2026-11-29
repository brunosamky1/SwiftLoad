package com.swiftload.app

import android.app.Activity
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Downloaded apps (APK / XAPK).
 * VDM does NOT ask for REQUEST_INSTALL_PACKAGES, so it never starts the installer itself: it shows where the file is
 * and opens the Download folder / Files app, where the user installs it. XAPK bundles need the store app they came from.
 */
object ApkHelp {
    fun isApk(item: DownloadItem) = item.mime == FileSniffer.APK_MIME ||
        item.title.endsWith(".apk", true) || item.title.endsWith(".apks", true)

    fun isXapk(item: DownloadItem) = item.mime == FileSniffer.XAPK_MIME || item.title.endsWith(".xapk", true)

    /** Shows the right sheet for an APK / XAPK; returns false for any other file. */
    fun handle(activity: Activity, item: DownloadItem): Boolean {
        when {
            isXapk(item) -> MaterialAlertDialogBuilder(activity)
                .setTitle(item.title)
                .setMessage("This is an XAPK bundle — install it with the store app that provided it.\n\n" +
                    "It is saved in ${folderOf(activity, item)}.")
                .setPositiveButton("OK", null)
                .setNeutralButton("Open Download folder") { _, _ -> openDownloads(activity) }
                .show()
            isApk(item) -> showApkSheet(activity, item)
            else -> return false
        }
        return true
    }

    private fun folderOf(c: Context, item: DownloadItem): String =
        item.fileUri?.let { Storage.relativeDirOf(c, Uri.parse(it)) }
            ?: "${Environment.DIRECTORY_DOWNLOADS}/${Storage.ROOT}/${Category.APP.folder}"

    private fun showApkSheet(activity: Activity, item: DownloadItem) {
        val dialog = BottomSheetDialog(activity)
        val dp = activity.resources.displayMetrics.density
        val pad = (20 * dp).toInt()
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun label(text: String, size: Float, color: Int, bold: Boolean = false, top: Int = 0) =
            box.addView(TextView(activity).apply {
                this.text = text
                textSize = size
                setTextColor(ContextCompat.getColor(activity, color))
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = (top * dp).toInt() })

        box.addView(TextView(activity).apply {
            text = "📱"
            textSize = 34f
            gravity = Gravity.CENTER
        })
        label("To install this app, open it from your Files app", 18f, R.color.text_primary, bold = true, top = 8)
        label("File", 12f, R.color.text_secondary, top = 14)
        label(item.title, 15f, R.color.text_primary)
        label("Folder", 12f, R.color.text_secondary, top = 10)
        label(folderOf(activity, item), 15f, R.color.text_primary)
        label("Open the Download folder, go to ${Storage.ROOT} → ${Category.APP.folder} and tap the file. " +
            "Android may ask you to allow installs from your Files app.", 13f, R.color.text_secondary, top = 12)
        box.addView(MaterialButton(activity).apply {
            text = "Open Download folder"
            setOnClickListener { dialog.dismiss(); openDownloads(activity) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (52 * dp).toInt()).apply { topMargin = (16 * dp).toInt() })
        box.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Close"
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (52 * dp).toInt()).apply { topMargin = (6 * dp).toInt() })
        dialog.setContentView(androidx.core.widget.NestedScrollView(activity).apply { addView(box) })
        dialog.show()
    }

    /** The system "Downloads" screen; else the Files app. */
    fun openDownloads(activity: Activity) {
        val tries = mutableListOf(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        if (Build.VERSION.SDK_INT >= 29) tries += Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_FILES)
        tries += Intent(Intent.ACTION_VIEW, Uri.parse("content://com.android.externalstorage.documents/root/primary"))
        for (i in tries) {
            if (runCatching { activity.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
        }
        Toast.makeText(activity, "Open your Files app → Download → ${Storage.ROOT} → ${Category.APP.folder}", Toast.LENGTH_LONG).show()
    }
}

/**
 * Once per launch: finished downloads still named ".bin" / ".dat" / no extension (or with an unknown type) are
 * checked by their first bytes and renamed, e.g. "uptodown-com.bin" -> "uptodown-com.apk" in Download/VDM/Apps.
 */
object FileTypeFix {
    private val SUSPECT = setOf("", "bin", "dat", "tmp", "temp", "download", "file")

    fun fixExisting(context: Context) {
        DownloadStore.items.value
            .filter { it.status == Status.DONE && it.fileUri != null && it.mode == Mode.FILE }
            .filter { FileSniffer.extOf(it.title) in SUSPECT || it.mime == null || it.mime == "application/octet-stream" }
            .forEach { item -> runCatching { fix(context, item) } }
    }

    private fun fix(c: Context, item: DownloadItem) {
        val uri = Uri.parse(item.fileUri)
        val kind = FileSniffer.sniffStream { c.contentResolver.openInputStream(uri) } ?: return
        val name = FileSniffer.fixedName(item.title, kind)
        val cat = Detector.categoryOf(kind.mime, name)
        if (Build.VERSION.SDK_INT >= 29 && uri.authority == MediaStore.AUTHORITY) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, Storage.sanitize(name))
                put(MediaStore.MediaColumns.MIME_TYPE, kind.mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/${Storage.ROOT}/${cat.folder}/")
            }
            val ok = runCatching { c.contentResolver.update(uri, values, null, null) > 0 }.getOrDefault(false)
            if (!ok) {
                // Some phones refuse a MIME / folder change: at least fix the name (Android derives the type from it)
                values.remove(MediaStore.MediaColumns.MIME_TYPE)
                values.remove(MediaStore.MediaColumns.RELATIVE_PATH)
                runCatching { c.contentResolver.update(uri, values, null, null) }
            }
        }
        DownloadStore.update(item.id, persist = true) { it.copy(title = name, mime = kind.mime, category = cat) }
    }
}
