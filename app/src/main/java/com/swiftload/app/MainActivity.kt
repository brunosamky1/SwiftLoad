package com.swiftload.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch

/** One activity with four tabs (fragments): Home | Play | Private | Settings. */
class MainActivity : AppCompatActivity() {

    private lateinit var bottomNav: BottomNavigationView

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    private val tabs = linkedMapOf(
        R.id.nav_download to "download",
        R.id.nav_play to "play",
        R.id.nav_private to "private",
        R.id.nav_settings to "settings",
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bottomNav = findViewById(R.id.bottomNav)

        if (savedInstanceState == null) {
            // Add all tabs once; switching tabs only shows/hides them, so each keeps its state.
            val tx = supportFragmentManager.beginTransaction()
            tabs.forEach { (id, tag) ->
                val f = newFragment(id)
                tx.add(R.id.fragmentContainer, f, tag)
                if (id != R.id.nav_download) tx.hide(f)
            }
            tx.commitNow()
        }
        bottomNav.setOnItemSelectedListener { showTab(it.itemId); true }
        bottomNav.setOnItemReselectedListener { }
        if (intent?.getBooleanExtra(EXTRA_OPEN_PLAY, false) == true) bottomNav.selectedItemId = R.id.nav_play
        updateSecure(bottomNav.selectedItemId)
        showApkHelp(intent)
        handleShortcut(intent)

        askPermissions()
        offerFolderMove()
        Ads.gatherConsent(this)

        // Back: other tabs go to Home first; on Home ask "Exit VDM?" (with a native ad)
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (bottomNav.selectedItemId != R.id.nav_download) bottomNav.selectedItemId = R.id.nav_download
                else confirmExit()
            }
        })
    }

    private fun confirmExit() {
        val v = layoutInflater.inflate(R.layout.dialog_exit, null)
        val d = MaterialAlertDialogBuilder(this).setView(v).create()
        Ads.bindNative(v.findViewById(R.id.exitAd), 0)
        v.findViewById<android.view.View>(R.id.btnExitCancel).setOnClickListener { d.dismiss() }
        v.findViewById<android.view.View>(R.id.btnExit).setOnClickListener { d.dismiss(); finish() }
        d.show()
    }

    /** Private vault: no screenshots and a blank preview in recent apps while it is shown. */
    private fun updateSecure(tabId: Int) {
        if (tabId == R.id.nav_private) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    /** Long-press shortcuts (res/xml/shortcuts.xml): Download video / Private Vault / My downloads. */
    private var pendingPaste = false

    private fun handleShortcut(i: Intent?) {
        val which = i?.getStringExtra(EXTRA_SHORTCUT) ?: return
        i.removeExtra(EXTRA_SHORTCUT)
        when (which) {
            "paste" -> { bottomNav.selectedItemId = R.id.nav_download; pendingPaste = true } // pasted when the window has focus
            "vault" -> bottomNav.selectedItemId = R.id.nav_private  // locked -> PIN screen
            "downloads" -> bottomNav.selectedItemId = R.id.nav_play
        }
    }

    private fun showApkHelp(i: Intent?) {
        val id = i?.getStringExtra(EXTRA_APK_ID) ?: return
        i.removeExtra(EXTRA_APK_ID)
        DownloadStore.get(id)?.let { ApkHelp.handle(this, it) }
    }

    fun isPrivateTabShown() = ::bottomNav.isInitialized && bottomNav.selectedItemId == R.id.nav_private

    fun openPrivateTab() { bottomNav.selectedItemId = R.id.nav_private }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        VaultLock.touch() // the vault's 1-minute auto-lock counts from the last touch
        return super.dispatchTouchEvent(ev)
    }

    /** Once after the rename: ask before moving earlier downloads from Download/SwiftLoad or Download/VidSaver to Download/VDM. */
    private fun offerFolderMove() {
        if (Settings.folderMoveAsked(this)) return
        lifecycleScope.launch {
            val old = FolderMove.oldFiles(applicationContext)
            if (old.isEmpty()) { Settings.setFolderMoveAsked(this@MainActivity); return@launch }
            if (isFinishing) return@launch
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("The app is now called VDM")
                .setMessage(
                    "New downloads are saved in Download/${Storage.ROOT}.\n\n" +
                        "Move your ${old.size} earlier download(s) there too?\n\n" +
                        "Either way they stay in the Play tab."
                )
                .setPositiveButton("Move") { _, _ ->
                    Settings.setFolderMoveAsked(this@MainActivity)
                    lifecycleScope.launch {
                        val moved = FolderMove.move(applicationContext, old)
                        Toast.makeText(this@MainActivity, "Moved $moved of ${old.size} file(s) to Download/${Storage.ROOT}", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Keep them there") { _, _ -> Settings.setFolderMoveAsked(this@MainActivity) }
                .setCancelable(false)
                .show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_PLAY, false)) bottomNav.selectedItemId = R.id.nav_play
        showApkHelp(intent)
        handleShortcut(intent)
    }

    private fun newFragment(id: Int): Fragment = when (id) {
        R.id.nav_play -> LibraryFragment()
        R.id.nav_private -> VaultFragment()
        R.id.nav_settings -> SettingsFragment()
        else -> DownloadFragment()
    }

    private fun showTab(id: Int) {
        updateSecure(id)
        val fm = supportFragmentManager
        val tx = fm.beginTransaction()
        tabs.forEach { (tabId, tag) ->
            val f = fm.findFragmentByTag(tag) ?: newFragment(tabId).also { tx.add(R.id.fragmentContainer, it, tag) }
            if (tabId == id) tx.show(f) else tx.hide(f)
        }
        tx.commit()
    }

    private fun askPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) needed += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT <= 29 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
    }

    /** IDM-like: if you copied a link, the app offers to download it as soon as you open it. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && pendingPaste) {
            // Android lets apps read the clipboard only while they have focus
            pendingPaste = false
            (supportFragmentManager.findFragmentByTag("download") as? DownloadFragment)?.pasteClipboard()
            clipboardText()?.let { Detector.extractUrl(it) }?.let { Settings.setLastClipboard(this, it) } // no extra "copied link" bar
            return
        }
        if (!hasFocus || isPrivateTabShown()) return
        val clip = clipboardText() ?: return
        val url = Detector.extractUrl(clip)?.takeIf { clip.contains("://") && !Blocklist.isBlocked(it) } ?: return
        if (url == Settings.lastClipboard(this)) return
        Settings.setLastClipboard(this, url)
        Snackbar.make(findViewById(R.id.fragmentContainer), "Copied link found:\n$url", Snackbar.LENGTH_LONG)
            .setAnchorView(bottomNav)
            .setAction("Download") { openShareFlow(this, url) }
            .show()
    }

    fun clipboardText(): String? {
        val cm = getSystemService(ClipboardManager::class.java) ?: return null
        val item = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return null
        return item.coerceToText(this)?.toString()?.trim()?.ifEmpty { null }
    }

    companion object {
        const val EXTRA_OPEN_PLAY = "open_play"
        /** From the "Download complete" notification of an APK / XAPK: show the install help sheet. */
        const val EXTRA_APK_ID = "apk_id"
        /** Set by the static app shortcuts: "paste", "vault" or "downloads". */
        const val EXTRA_SHORTCUT = "shortcut"

        /** Re-uses the same detect → download pop-up as the Share menu. */
        fun openShareFlow(context: android.content.Context, url: String) {
            context.startActivity(
                Intent(context, ShareActivity::class.java).setAction(Intent.ACTION_VIEW).setData(Uri.parse(url))
            )
        }
    }
}
