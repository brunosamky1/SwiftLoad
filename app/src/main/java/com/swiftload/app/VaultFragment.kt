package com.swiftload.app

import android.app.Activity
import android.content.ClipData
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "Private" tab: PIN-locked, encrypted vault (see [Vault], [VaultLock]).
 * Grid with folders, sort, multi-select; import from the gallery; move out; share; backup / restore.
 * MainActivity sets FLAG_SECURE while this tab is visible. No ads in here.
 */
class VaultFragment : Fragment(R.layout.fragment_vault) {

    private lateinit var setupBox: View
    private lateinit var lockBox: View
    private lateinit var contentBox: View
    private lateinit var pinInput: EditText
    private lateinit var lockMsg: TextView
    private lateinit var title: TextView
    private lateinit var btnUp: View
    private lateinit var empty: TextView
    private lateinit var selectionBar: View
    private lateinit var selCount: TextView

    private var folder: String? = null           // null = main view
    private val selected = linkedSetOf<String>()
    private var askedBiometric = false
    /** True between the PIN check and the end of the "before the vault opens" interstitial: nothing private is shown. */
    private var adGate = false
    private val adapter = VaultAdapter()

    private fun uiPrefs() = requireContext().getSharedPreferences("vault_ui", Context.MODE_PRIVATE)
    private var sort: Int
        get() = uiPrefs().getInt("sort", 0)
        set(v) = uiPrefs().edit().putInt("sort", v).apply()

    // ---------------------------------------------------------------- system screens (keep the vault unlocked)

    private val pickMedia = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris ->
        VaultLock.externalScreenOpen = false
        if (uris.isNotEmpty()) importUris(uris)
    }

    private val deleteRequest = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        VaultLock.externalScreenOpen = false
        toast(if (res.resultCode == Activity.RESULT_OK) "Originals deleted from your gallery" else "Originals kept in your gallery")
    }

    private val shareLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        VaultLock.externalScreenOpen = false
        // Give the other app a moment to finish reading, then wipe the decrypted copies
        val app = requireContext().applicationContext
        (app as App).appScope.launch { delay(15_000); Vault.wipeTemp(app) }
    }

    private var pendingBackupPassword: CharArray? = null
    private val createBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        VaultLock.externalScreenOpen = false
        val pw = pendingBackupPassword; pendingBackupPassword = null
        if (uri != null && pw != null) runBackup(uri, pw)
    }

    private val openBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        VaultLock.externalScreenOpen = false
        if (uri != null) askPassword("Restore vault", "Password of the backup", confirm = false) { runRestore(uri, it) }
    }

    private fun launchExternal(block: () -> Unit) {
        VaultLock.externalScreenOpen = true
        runCatching(block).onFailure { VaultLock.externalScreenOpen = false; toast("Not available on this phone") }
    }

    // ---------------------------------------------------------------- setup of the views

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        setupBox = view.findViewById(R.id.setupBox)
        lockBox = view.findViewById(R.id.lockBox)
        contentBox = view.findViewById(R.id.contentBox)
        pinInput = view.findViewById(R.id.pinInput)
        lockMsg = view.findViewById(R.id.lockMsg)
        title = view.findViewById(R.id.vaultTitle)
        btnUp = view.findViewById(R.id.btnUp)
        empty = view.findViewById(R.id.vaultEmpty)
        selectionBar = view.findViewById(R.id.selectionBar)
        selCount = view.findViewById(R.id.selCount)

        view.findViewById<View>(R.id.btnSetup).setOnClickListener { startSetup() }
        view.findViewById<View>(R.id.btnUnlock).setOnClickListener { tryUnlock() }
        view.findViewById<View>(R.id.btnFingerprint).setOnClickListener { promptBiometric { adGate = true; VaultLock.unlock() } }
        view.findViewById<View>(R.id.btnForgot).setOnClickListener { forgotPin() }
        pinInput.doAfterTextChanged { t ->
            lockMsg.text = ""
            if ((t?.length ?: 0) == VaultLock.pinLength(requireContext())) tryUnlock()
        }

        btnUp.setOnClickListener { folder = null; clearSelection(); render() }
        view.findViewById<View>(R.id.btnLock).setOnClickListener { VaultLock.lock() }
        view.findViewById<View>(R.id.btnSort).setOnClickListener { chooseSort() }
        view.findViewById<View>(R.id.btnMore).setOnClickListener { moreMenu() }
        view.findViewById<View>(R.id.btnImport).setOnClickListener { importFromGallery() }
        view.findViewById<View>(R.id.btnNewFolder).setOnClickListener { newFolder() }
        view.findViewById<View>(R.id.btnSelClose).setOnClickListener { clearSelection() }
        view.findViewById<View>(R.id.btnSelOut).setOnClickListener { moveOut(selectedItems()) }
        view.findViewById<View>(R.id.btnSelShare).setOnClickListener { share(selectedItems()) }
        view.findViewById<View>(R.id.btnSelFolder).setOnClickListener { chooseFolder(selectedItems()) }
        view.findViewById<View>(R.id.btnSelDelete).setOnClickListener { delete(selectedItems()) }

        val grid = view.findViewById<RecyclerView>(R.id.grid)
        grid.layoutManager = GridLayoutManager(requireContext(), 3)
        grid.adapter = adapter
        grid.itemAnimator = null

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(VaultLock.unlocked, Vault.items, Vault.folders) { u, _, _ -> u }.collect { render() }
            }
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) { askedBiometric = false; render() } else hideKeyboard()
    }

    override fun onResume() {
        super.onResume()
        if (!isHidden) render()
    }

    private fun render() {
        if (view == null) return
        val c = requireContext()
        val state = when {
            !VaultLock.isSetUp(c) -> 0
            !VaultLock.unlocked.value -> 1
            adGate -> 3 // waiting for the interstitial: show nothing
            else -> 2
        }
        setupBox.visibility = if (state == 0) View.VISIBLE else View.GONE
        lockBox.visibility = if (state == 1) View.VISIBLE else View.GONE
        contentBox.visibility = if (state == 2) View.VISIBLE else View.GONE
        // The only banner in Private is on the PIN screen
        val lockAd = lockBox.findViewById<FrameLayout>(R.id.lockAdSlot)
        if (state == 1) { if (lockAd.childCount == 0) Ads.bindBanner(lockAd, requireActivity()) }
        else { lockAd.removeAllViews(); lockAd.visibility = View.GONE }
        when (state) {
            1 -> showLockScreen()
            2 -> renderContent()
            else -> {}
        }
    }

    private fun showLockScreen() {
        val c = requireContext()
        selected.clear(); folder = null
        val bio = VaultLock.biometricEnabled(c) && biometricAvailable()
        view?.findViewById<View>(R.id.btnFingerprint)?.visibility = if (bio) View.VISIBLE else View.GONE
        VaultLock.waitMs(c).let { if (it > 0) lockMsg.text = "Too many wrong PINs. Try again in ${it / 1000 + 1} s." }
        if (isHidden || !isResumed) return
        if (bio && !askedBiometric) {
            askedBiometric = true
            promptBiometric { adGate = true; VaultLock.unlock() }
        } else if (!bio) {
            pinInput.requestFocus()
            pinInput.postDelayed({
                if (lockBox.visibility == View.VISIBLE && !isHidden)
                    requireContext().getSystemService(InputMethodManager::class.java)?.showSoftInput(pinInput, 0)
            }, 250)
        }
    }

    private fun tryUnlock() {
        val c = requireContext()
        val pin = pinInput.text.toString()
        if (!VaultLock.isValidPin(pin)) { lockMsg.text = "Enter your 4–6 digit PIN"; return }
        adGate = true // set before the vault state changes, so no private file flashes on screen
        val r = VaultLock.tryPin(c, pin)
        if (r != VaultLock.Result.Ok) adGate = false
        when (r) {
            VaultLock.Result.Ok -> { pinInput.setText(""); hideKeyboard(); openVault() }
            is VaultLock.Result.Wrong -> { pinInput.setText(""); lockMsg.text = "Wrong PIN. ${r.triesLeft} tries left." }
            is VaultLock.Result.Wait -> { pinInput.setText(""); lockMsg.text = "Too many wrong PINs. Try again in ${r.ms / 1000 + 1} s." }
        }
    }

    /** After the PIN / fingerprint: one interstitial (max once per 5 min, see AdsManager), then the files. */
    private fun openVault() {
        val c = requireContext().applicationContext
        val show = {
            adGate = false
            if (view != null) viewLifecycleOwner.lifecycleScope.launch {
                runCatching { Vault.load(c) }.onFailure { toast("Private files could not be opened: ${it.message}") }
                render()
            }
        }
        if (adGate) { render(); Ads.showBeforeVault(requireActivity()) { show() } } else show()
    }

    // ---------------------------------------------------------------- first use / PIN

    private fun startSetup() {
        askNewPin("Create a PIN") { pin ->
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Security question (to reset a forgotten PIN)")
                .setItems(VaultLock.QUESTIONS) { _, q ->
                    askText(VaultLock.QUESTIONS[q], "Your answer", password = false) { answer ->
                        if (answer.isBlank()) "Please type an answer" else {
                            VaultLock.setUp(requireContext(), pin, q, answer)
                            afterSetup()
                            null
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun afterSetup() {
        val c = requireContext()
        val finish = {
            MaterialAlertDialogBuilder(c)
                .setTitle("Important")
                .setMessage(getString(R.string.vault_warning) + "\n\nBackup is in ⋮ → Backup vault.")
                .setPositiveButton("Got it") { _, _ -> VaultLock.setWarningShown(c); adGate = true; VaultLock.unlock(); openVault() }
                .setCancelable(false)
                .show()
        }
        if (biometricAvailable()) {
            MaterialAlertDialogBuilder(c)
                .setTitle("Use fingerprint too?")
                .setMessage("Unlock Private with your fingerprint. Your PIN keeps working.")
                .setPositiveButton("Use fingerprint") { _, _ ->
                    promptBiometric(onFail = { finish() }) { VaultLock.setBiometric(c, true); finish() }
                }
                .setNegativeButton("Not now") { _, _ -> finish() }
                .setCancelable(false)
                .show()
        } else finish()
    }

    /** Asks a new PIN twice. */
    private fun askNewPin(title: String, onPin: (String) -> Unit) {
        askText(title, "4–6 digits", password = true, numeric = true) { pin ->
            if (!VaultLock.isValidPin(pin)) "The PIN must have 4 to 6 digits" else {
                askText("Type the PIN again", "Same PIN", password = true, numeric = true) { again ->
                    if (again != pin) "The PINs are not the same" else { onPin(pin); null }
                }
                null
            }
        }
    }

    private fun forgotPin() {
        val c = requireContext()
        askText(VaultLock.question(c), "Your answer", password = false) { answer ->
            if (!VaultLock.checkAnswer(c, answer)) "That answer is not right" else {
                askNewPin("Choose a new PIN") { pin ->
                    VaultLock.changePin(c, pin)
                    toast("PIN changed")
                    adGate = true; VaultLock.unlock(); openVault()
                }
                null
            }
        }
    }

    private fun biometricAvailable() = BiometricManager.from(requireContext())
        .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS

    private fun promptBiometric(onFail: () -> Unit = {}, onOk: () -> Unit) {
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(requireContext()),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { onOk(); if (VaultLock.unlocked.value) openVault() }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) { onFail() }
            })
        runCatching {
            prompt.authenticate(
                BiometricPrompt.PromptInfo.Builder()
                    .setTitle("Unlock Private")
                    .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
                    .setNegativeButtonText("Use PIN")
                    .build()
            )
        }.onFailure { onFail() }
    }

    // ---------------------------------------------------------------- grid

    /** Rows of the current view: folders first (main view only), then files. */
    private sealed class Cell {
        data class Folder(val name: String, val count: Int) : Cell()
        data class File(val item: VaultItem) : Cell()
    }

    private fun currentFiles(): List<VaultItem> {
        val f = folder ?: ""
        val list = Vault.items.value.filter { it.folder == f }
        return when (sort) {
            1 -> list.sortedByDescending { it.size }
            2 -> list.sortedBy { it.name.lowercase(Locale.ROOT) }
            else -> list.sortedByDescending { it.addedAt }
        }
    }

    private fun renderContent() {
        val files = currentFiles()
        val cells = mutableListOf<Cell>()
        if (folder == null) {
            val counts = Vault.items.value.groupingBy { it.folder }.eachCount()
            Vault.folders.value.forEach { cells += Cell.Folder(it, counts[it] ?: 0) }
        }
        files.forEach { cells += Cell.File(it) }
        selected.retainAll(files.map { it.id }.toSet())
        adapter.submit(cells)
        title.text = folder ?: "Private"
        btnUp.visibility = if (folder != null) View.VISIBLE else View.GONE
        empty.visibility = if (cells.isEmpty()) View.VISIBLE else View.GONE
        renderSelection()
    }

    private fun renderSelection() {
        selectionBar.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
        selCount.text = "${selected.size} selected"
        adapter.notifyItemRangeChanged(0, adapter.itemCount, "sel")
    }

    private fun clearSelection() { selected.clear(); renderSelection() }

    private fun selectedItems() = Vault.items.value.filter { it.id in selected }

    private fun onCellClick(cell: Cell) {
        when (cell) {
            is Cell.Folder -> if (selected.isEmpty()) { folder = cell.name; render() }
            is Cell.File -> if (selected.isNotEmpty()) toggle(cell.item.id) else open(cell.item)
        }
    }

    private fun onCellLongClick(cell: Cell) {
        when (cell) {
            is Cell.Folder -> folderMenu(cell.name)
            is Cell.File -> toggle(cell.item.id)
        }
    }

    private fun toggle(id: String) {
        if (!selected.add(id)) selected.remove(id)
        renderSelection()
    }

    private fun open(item: VaultItem) {
        if (item.isImage || item.isVideo || item.isAudio) {
            val viewable = currentFiles().filter { it.isImage || it.isVideo || it.isAudio }
            VaultViewerActivity.open(requireContext(), viewable, viewable.indexOf(item).coerceAtLeast(0))
            return
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(item.name)
            .setItems(arrayOf("Open with other app", "Share", "Move out", "Delete")) { _, w ->
                when (w) {
                    0 -> openWith(item)
                    1 -> share(listOf(item))
                    2 -> moveOut(listOf(item))
                    else -> delete(listOf(item))
                }
            }
            .show()
    }

    private inner class VaultAdapter : RecyclerView.Adapter<VaultAdapter.VH>() {
        private var cells: List<Cell> = emptyList()

        @android.annotation.SuppressLint("NotifyDataSetChanged")
        fun submit(list: List<Cell>) { cells = list; notifyDataSetChanged() }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val icon: TextView = v.findViewById(R.id.cellIcon)
            val thumb: ImageView = v.findViewById(R.id.cellThumb)
            val badge: TextView = v.findViewById(R.id.cellBadge)
            val name: TextView = v.findViewById(R.id.cellName)
            val sel: View = v.findViewById(R.id.cellSelected)
            val check: View = v.findViewById(R.id.cellCheck)
        }

        override fun getItemCount() = cells.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_vault, parent, false)
            val side = (parent.width - parent.paddingLeft - parent.paddingRight) / 3 - (6 * parent.resources.displayMetrics.density).toInt()
            if (side > 0) v.layoutParams = v.layoutParams.apply { height = side }
            return VH(v)
        }

        override fun onBindViewHolder(h: VH, position: Int, payloads: MutableList<Any>) {
            if (payloads.contains("sel")) bindSelection(h, cells[position]) else onBindViewHolder(h, position)
        }

        private fun bindSelection(h: VH, cell: Cell) {
            val on = cell is Cell.File && cell.item.id in selected
            h.sel.visibility = if (on) View.VISIBLE else View.GONE
            h.check.visibility = if (on) View.VISIBLE else View.GONE
        }

        override fun onBindViewHolder(h: VH, position: Int) {
            val cell = cells[position]
            h.itemView.setOnClickListener { onCellClick(cell) }
            h.itemView.setOnLongClickListener { onCellLongClick(cell); true }
            bindSelection(h, cell)
            h.thumb.setImageDrawable(null)
            when (cell) {
                is Cell.Folder -> {
                    h.thumb.tag = null
                    h.icon.text = "📁"
                    h.name.text = "${cell.name} (${cell.count})"
                    h.badge.visibility = View.GONE
                }
                is Cell.File -> {
                    val it = cell.item
                    h.icon.text = when (it.category) {
                        Category.VIDEO -> "🎬"; Category.AUDIO -> "🎵"; Category.IMAGE -> "🖼️"
                        Category.DOCUMENT -> "📄"; Category.ARCHIVE -> "🗜️"; Category.APP -> "📦"; else -> "📁"
                    }.let { e -> if (it.category == Category.OTHER) "📎" else e }
                    h.name.text = it.name
                    val badge = if (it.durationMs > 0) formatDuration(it.durationMs) else ""
                    h.badge.text = badge
                    h.badge.visibility = if (badge.isEmpty()) View.GONE else View.VISIBLE
                    h.thumb.tag = it.id
                    if (it.hasThumb) {
                        val cached = Vault.thumbCache.get(it.id)
                        if (cached != null) h.thumb.setImageBitmap(cached)
                        else viewLifecycleOwner.lifecycleScope.launch {
                            val bmp = runCatching { Vault.thumb(requireContext().applicationContext, it) }.getOrNull()
                            if (h.thumb.tag == it.id && bmp != null) h.thumb.setImageBitmap(bmp)
                        }
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- actions

    private fun chooseSort() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Sort by")
            .setSingleChoiceItems(arrayOf("Date (newest first)", "Size (largest first)", "Name (A–Z)"), sort) { d, w ->
                sort = w; d.dismiss(); renderContent()
            }
            .show()
    }

    private fun moreMenu() {
        val c = requireContext()
        val options = mutableListOf<Pair<String, () -> Unit>>(
            "Import from gallery" to { importFromGallery() },
            "New folder" to { newFolder() },
            "Backup vault (password .zip)" to { startBackup() },
            "Restore vault" to { launchExternal { openBackup.launch(arrayOf("application/zip", "application/octet-stream")) } },
            "Change PIN" to { askNewPin("New PIN") { VaultLock.changePin(c, it); toast("PIN changed") } },
        )
        if (biometricAvailable()) {
            val on = VaultLock.biometricEnabled(c)
            options += (if (on) "Turn fingerprint off" else "Turn fingerprint on") to {
                if (on) { VaultLock.setBiometric(c, false); toast("Fingerprint off") }
                else promptBiometric { VaultLock.setBiometric(c, true); toast("Fingerprint on") }
            }
        }
        options += "About Private" to {
            info("About Private",
                "• Files are encrypted (AES-256-GCM, key protected by the Android Keystore) and stored only inside VDM.\n" +
                    "• They never appear in Gallery, Files or other apps. Screenshots are blocked here.\n" +
                    "• Private locks when you leave the app and after 1 minute without use.\n\n" +
                    getString(R.string.vault_warning))
        }
        options += "Lock now" to { VaultLock.lock() }
        MaterialAlertDialogBuilder(c)
            .setItems(options.map { it.first }.toTypedArray()) { _, i -> options[i].second() }
            .show()
    }

    private fun newFolder(then: ((String) -> Unit)? = null) {
        askText("New folder", "Folder name", password = false) { name ->
            val n = name.trim().take(40)
            if (n.isEmpty()) "Type a name" else {
                viewLifecycleOwner.lifecycleScope.launch { Vault.createFolder(requireContext().applicationContext, n); then?.invoke(n) }
                null
            }
        }
    }

    private fun folderMenu(name: String) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(name)
            .setItems(arrayOf("Open", "Rename", "Delete folder (files stay in Private)")) { _, w ->
                val c = requireContext().applicationContext
                when (w) {
                    0 -> { folder = name; render() }
                    1 -> askText("Rename folder", "Folder name", password = false, initial = name) { new ->
                        val n = new.trim().take(40)
                        if (n.isEmpty()) "Type a name" else { viewLifecycleOwner.lifecycleScope.launch { Vault.renameFolder(c, name, n) }; null }
                    }
                    else -> viewLifecycleOwner.lifecycleScope.launch { Vault.deleteFolder(c, name) }
                }
            }
            .show()
    }

    private fun chooseFolder(items: List<VaultItem>) {
        if (items.isEmpty()) return
        val folders = Vault.folders.value
        val labels = (listOf("＋ New folder…", "Main view (no folder)") + folders).toTypedArray()
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Move ${items.size} file(s) to")
            .setItems(labels) { _, w ->
                val c = requireContext().applicationContext
                val move = { f: String ->
                    viewLifecycleOwner.lifecycleScope.launch { Vault.moveToFolder(c, items.map { it.id }, f); clearSelection() }
                    Unit
                }
                when (w) {
                    0 -> newFolder { move(it) }
                    1 -> move("")
                    else -> move(folders[w - 2])
                }
            }
            .show()
    }

    private fun delete(items: List<VaultItem>) {
        if (items.isEmpty()) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Delete ${items.size} file(s)?")
            .setMessage("They are deleted for good. This cannot be undone.")
            .setPositiveButton("Delete") { _, _ ->
                val c = requireContext().applicationContext
                viewLifecycleOwner.lifecycleScope.launch { Vault.delete(c, items.map { it.id }); clearSelection(); toast("Deleted") }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun moveOut(items: List<VaultItem>) {
        if (items.isEmpty()) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Move ${items.size} file(s) out?")
            .setMessage("They go back to Download/${Storage.ROOT} and are visible in Gallery, Files and the Play tab again.")
            .setPositiveButton("Move out") { _, _ ->
                busy("Moving out…") { progress ->
                    var done = 0
                    items.forEach {
                        progress("Moving out ${done + 1} of ${items.size}…")
                        Vault.moveOut(requireContext().applicationContext, it); done++
                    }
                    clearSelection()
                    "Moved $done file(s) to Download/${Storage.ROOT}"
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun share(items: List<VaultItem>) {
        if (items.isEmpty()) return
        busy("Preparing…") { _ ->
            val c = requireContext()
            val uris = items.map { FileProvider.getUriForFile(c, "${c.packageName}.files", Vault.decryptToTemp(c, it)) }
            val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).apply {
                type = items[0].mime; putExtra(Intent.EXTRA_STREAM, uris[0])
            } else Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = if (items.map { it.mime.substringBefore('/') }.distinct().size == 1) items[0].mime.substringBefore('/') + "/*" else "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
            send.clipData = ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            launchExternal { shareLauncher.launch(Intent.createChooser(send, "Share")) }
            clearSelection()
            null
        }
    }

    private fun openWith(item: VaultItem) {
        busy("Preparing…") { _ ->
            val c = requireContext()
            val uri = FileProvider.getUriForFile(c, "${c.packageName}.files", Vault.decryptToTemp(c, item))
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, item.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            launchExternal { shareLauncher.launch(Intent.createChooser(view, "Open with")) }
            null
        }
    }

    // ---------------------------------------------------------------- import from gallery

    private fun importFromGallery() {
        launchExternal { pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) }
    }

    private fun importUris(uris: List<Uri>) {
        val c = requireContext().applicationContext
        val imported = mutableListOf<Uri>()
        busy("Importing…") { progress ->
            uris.forEachIndexed { i, uri ->
                progress("Importing ${i + 1} of ${uris.size}…")
                val mime = c.contentResolver.getType(uri) ?: "application/octet-stream"
                val name = displayName(c, uri) ?: "file-${System.currentTimeMillis()}.${mime.substringAfter('/')}"
                val cat = Detector.categoryOf(mime, name)
                runCatching { Vault.addUri(c, uri, name, mime, cat) }.onSuccess { imported += uri }
            }
            if (imported.isNotEmpty()) offerDeleteOriginals(imported)
            "Imported ${imported.size} of ${uris.size} file(s) into Private"
        }
    }

    private fun offerDeleteOriginals(uris: List<Uri>) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Delete the originals?")
            .setMessage("The ${uris.size} file(s) are now in Private. Delete the originals so they no longer appear in your gallery?")
            .setPositiveButton("Delete originals") { _, _ -> deleteOriginals(uris) }
            .setNegativeButton("Keep", null)
            .show()
    }

    /** Photo picker uris -> MediaStore uris, then Android's own "Allow VDM to delete?" (createDeleteRequest). */
    private fun deleteOriginals(uris: List<Uri>) {
        val c = requireContext()
        val media = uris.mapNotNull { toMediaStoreUri(c, it) }
        if (Build.VERSION.SDK_INT >= 30 && media.isNotEmpty()) {
            runCatching {
                val pi = MediaStore.createDeleteRequest(c.contentResolver, media)
                launchExternal { deleteRequest.launch(IntentSenderRequest.Builder(pi.intentSender).build()) }
            }.onSuccess { return }
        }
        val deleted = uris.count { u ->
            runCatching {
                if (DocumentsContract.isDocumentUri(c, u)) DocumentsContract.deleteDocument(c.contentResolver, u)
                else c.contentResolver.delete(u, null, null) > 0
            }.getOrDefault(false)
        }
        toast(if (deleted == uris.size) "Originals deleted" else "Some originals could not be deleted — delete them in your Gallery app")
    }

    private fun toMediaStoreUri(c: Context, uri: Uri): Uri? {
        if (uri.authority == MediaStore.AUTHORITY && uri.pathSegments.contains("picker")) {
            val id = uri.lastPathSegment?.toLongOrNull() ?: return null
            val mime = c.contentResolver.getType(uri) ?: ""
            val base = if (mime.startsWith("video")) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            return ContentUris.withAppendedId(base, id)
        }
        if (uri.authority == MediaStore.AUTHORITY) return uri
        if (Build.VERSION.SDK_INT >= 29 && DocumentsContract.isDocumentUri(c, uri)) {
            return runCatching { MediaStore.getMediaUri(c, uri) }.getOrNull()
        }
        return null
    }

    private fun displayName(c: Context, uri: Uri): String? = runCatching {
        c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cur ->
            if (cur.moveToFirst()) cur.getString(0) else null
        }
    }.getOrNull()

    // ---------------------------------------------------------------- backup / restore

    private fun startBackup() {
        if (Vault.items.value.isEmpty()) { toast("Private is empty — nothing to back up"); return }
        askPassword("Backup vault", "Choose a password for the backup .zip (at least 6 characters). You need it to restore.", confirm = true) { pw ->
            pendingBackupPassword = pw
            val name = "VDM-private-backup-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".zip"
            launchExternal { createBackup.launch(name) }
        }
    }

    private fun runBackup(uri: Uri, password: CharArray) {
        val c = requireContext().applicationContext
        busy("Backing up…") { progress ->
            withContext(Dispatchers.IO) {
                c.contentResolver.openOutputStream(uri)!!.use { out ->
                    Vault.backup(c, out, password) { i, n -> progress("Backing up ${minOf(i + 1, n)} of $n…") }
                }
            }
            password.fill(' ')
            "Backup saved. Keep the password safe — without it the backup can't be opened."
        }
    }

    private fun runRestore(uri: Uri, password: CharArray) {
        val c = requireContext().applicationContext
        busy("Restoring…") { progress ->
            val n = try {
                withContext(Dispatchers.IO) {
                    c.contentResolver.openInputStream(uri)!!.use { inp -> Vault.restore(c, inp, password) { progress("Restored $it file(s)…") } }
                }
            } catch (e: Vault.WrongPasswordException) {
                return@busy "Wrong password, or this is not a VDM backup."
            } finally { password.fill(' ') }
            "Restored $n file(s) into Private"
        }
    }

    // ---------------------------------------------------------------- dialogs

    /**
     * Runs [work] with a small "please wait" dialog; the vault doesn't auto-lock meanwhile.
     * [work] returns the message to show at the end (or null).
     */
    private fun busy(start: String, work: suspend (progress: (String) -> Unit) -> String?) {
        val c = requireContext()
        val text = TextView(c).apply {
            val p = (24 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p / 2); textSize = 15f; this.text = start
            setTextColor(ContextCompat.getColor(c, R.color.text_primary))
        }
        val dialog = MaterialAlertDialogBuilder(c).setView(text).setCancelable(false).show()
        val token = "busy-" + System.nanoTime()
        VaultLock.setBusy(token, true)
        viewLifecycleOwner.lifecycleScope.launch {
            val msg = try {
                work { s -> text.post { text.text = s } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                "Something went wrong: ${e.message?.take(150)}"
            } finally {
                VaultLock.setBusy(token, false)
                runCatching { dialog.dismiss() }
            }
            msg?.let { toast(it) }
        }
    }

    /** Text input dialog that stays open while [onOk] returns an error message. */
    private fun askText(
        title: String, hint: String, password: Boolean, numeric: Boolean = false, initial: String = "",
        onOk: (String) -> String?,
    ) {
        val c = requireContext()
        val input = EditText(c).apply {
            this.hint = hint
            setText(initial)
            setSingleLine()
            inputType = when {
                numeric && password -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                numeric -> InputType.TYPE_CLASS_NUMBER
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                else -> InputType.TYPE_CLASS_TEXT
            }
            if (numeric) filters = arrayOf(android.text.InputFilter.LengthFilter(6))
        }
        val error = TextView(c).apply { setTextColor(ContextCompat.getColor(c, R.color.error)); textSize = 13f }
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            val p = (22 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
            addView(input); addView(error)
        }
        val d: AlertDialog = MaterialAlertDialogBuilder(c)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("OK", null)
            .setNegativeButton("Cancel", null)
            .show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val err = onOk(input.text.toString())
            if (err == null) d.dismiss() else error.text = err
        }
        input.requestFocus()
        input.postDelayed({ c.getSystemService(InputMethodManager::class.java)?.showSoftInput(input, 0) }, 200)
    }

    private fun askPassword(title: String, message: String, confirm: Boolean, onOk: (CharArray) -> Unit) {
        val c = requireContext()
        fun field(h: String) = EditText(c).apply {
            hint = h; setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val p1 = field("Password")
        val p2 = field("Password again")
        val error = TextView(c).apply { setTextColor(ContextCompat.getColor(c, R.color.error)); textSize = 13f }
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            val p = (22 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
            addView(TextView(c).apply { text = message; setTextColor(ContextCompat.getColor(c, R.color.text_secondary)) })
            addView(p1); if (confirm) addView(p2); addView(error)
        }
        val d = MaterialAlertDialogBuilder(c).setTitle(title).setView(box)
            .setPositiveButton("OK", null).setNegativeButton("Cancel", null).show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val a = p1.text.toString()
            when {
                confirm && a.length < 6 -> error.text = "Use at least 6 characters"
                a.isEmpty() -> error.text = "Type the password"
                confirm && a != p2.text.toString() -> error.text = "The passwords are not the same"
                else -> { d.dismiss(); onOk(a.toCharArray()) }
            }
        }
    }

    private fun info(title: String, text: String) {
        MaterialAlertDialogBuilder(requireContext()).setTitle(title).setMessage(text).setPositiveButton("OK", null).show()
    }

    private fun hideKeyboard() {
        if (!::pinInput.isInitialized) return
        requireContext().getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(pinInput.windowToken, 0)
    }

    private fun toast(s: String) { context?.let { Toast.makeText(it, s, Toast.LENGTH_LONG).show() } }
}

/** "Move to Private" from any finished download (long-press menu). */
object VaultActions {
    fun moveDownload(activity: Activity, item: DownloadItem) {
        val uri = item.fileUri?.let(Uri::parse) ?: return
        if (!VaultLock.isSetUp(activity)) {
            MaterialAlertDialogBuilder(activity)
                .setTitle("Set up Private first")
                .setMessage("Create a PIN in the Private tab, then move files there.")
                .setPositiveButton("Open Private") { _, _ -> (activity as? MainActivity)?.openPrivateTab() }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Move to Private?")
            .setMessage("“${item.title}” is encrypted into Private and removed from Download/${Storage.ROOT}, Gallery and the Play tab.")
            .setPositiveButton("Move") { _, _ ->
                val app = activity.applicationContext as App
                Toast.makeText(app, "Moving to Private…", Toast.LENGTH_SHORT).show()
                app.appScope.launch(Dispatchers.Main) {
                    val result = runCatching {
                        val mime = item.mime ?: app.contentResolver.getType(uri) ?: "application/octet-stream"
                        val name = withContext(Dispatchers.IO) {
                            runCatching {
                                app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                            }.getOrNull()
                        } ?: item.title
                        Vault.addUri(app, uri, name, mime, item.category)
                        withContext(Dispatchers.IO) { runCatching { app.contentResolver.delete(uri, null, null) } }
                        DownloadStore.remove(item.id)
                    }
                    Toast.makeText(app, if (result.isSuccess) "Moved to Private" else "Could not move: ${result.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

