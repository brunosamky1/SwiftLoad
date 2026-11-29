package com.swiftload.app

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch
import java.net.URLEncoder

/**
 * Home tab: link bar, "Download from" site buttons, running downloads, banner ad.
 *  - a link   -> the same detect & download pop-up as Share
 *  - words    -> web search in the in-app browser (the media sniffer finds the files)
 *  - a site   -> opens in the in-app browser with the "Download video (N)" button
 * YouTube downloads are not supported (see Blocklist).
 */
class DownloadFragment : Fragment(R.layout.fragment_download) {

    private var activeCount = 0
    private lateinit var input: EditText
    private lateinit var list: RecyclerView
    private lateinit var btnQueue: MaterialButton
    private lateinit var adSlot: FrameLayout

    private val activeAdapter = DownloadAdapter(
        onAction = { ItemActions.primary(requireActivity(), it) },
        onLongPress = { ItemActions.showMenu(requireActivity(), it) },
    )
    private val sitesAdapter = SitesAdapter { site -> BrowserActivity.open(requireContext(), site.url, site.name) }
    private val activeHeader = SectionHeaderAdapter("Downloading")
    private val concat = ConcatAdapter(sitesAdapter, activeHeader, activeAdapter)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        input = view.findViewById(R.id.input)
        list = view.findViewById(R.id.list)
        btnQueue = view.findViewById(R.id.btnQueue)
        adSlot = view.findViewById(R.id.adSlot)
        val btnClear = view.findViewById<View>(R.id.btnClear)

        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = concat
        list.itemAnimator = null

        input.setOnEditorActionListener { _, id, ev ->
            val enter = ev?.keyCode == KeyEvent.KEYCODE_ENTER && ev.action == KeyEvent.ACTION_DOWN
            if (id == EditorInfo.IME_ACTION_SEARCH || id == EditorInfo.IME_ACTION_GO || enter) { submit(); true } else false
        }
        input.doAfterTextChanged { btnClear.visibility = if (it.isNullOrEmpty()) View.GONE else View.VISIBLE }
        btnClear.setOnClickListener { input.setText("") }
        view.findViewById<View>(R.id.btnGo).setOnClickListener { submit() }
        view.findViewById<View>(R.id.btnPaste).setOnClickListener {
            val text = (activity as? MainActivity)?.clipboardText()
            if (text == null) toast("Clipboard is empty") else { input.setText(text); input.setSelection(text.length) }
        }
        btnQueue.setOnClickListener { startActivity(Intent(requireContext(), QueueActivity::class.java)) }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    val chip = view.findViewById<View>(R.id.vpnChip)
                    NetworkWatch.vpnOn.collect { chip.visibility = if (it) View.VISIBLE else View.GONE }
                }
                launch {
                    // Banner (again) when ads become ready or the no-ads hour ends
                    Ads.adsChanged.collect { if (adSlot.childCount == 0 || !Ads.adsAllowed()) Ads.bindBanner(adSlot, requireActivity()) }
                }
                DownloadStore.items.collect { all ->
                    // Running first, then waiting / scheduled in queue order, then failed & cancelled
                    val active = all.filter { it.status != Status.DONE }.sortedWith(
                        compareBy<DownloadItem> {
                            when (it.status) {
                                Status.RUNNING -> 0; Status.QUEUED -> 1; Status.SCHEDULED -> 2; else -> 3
                            }
                        }.thenBy { if (it.status == Status.QUEUED || it.status == Status.SCHEDULED) it.queueOrder else -it.createdAt }
                    )
                    activeCount = active.size
                    activeAdapter.submitList(active)
                    activeHeader.visible = active.isNotEmpty()
                    sitesAdapter.showHint = active.isEmpty()
                    val queued = all.count { it.status == Status.RUNNING || it.status == Status.QUEUED || it.status == Status.SCHEDULED }
                    btnQueue.visibility = if (queued > 0) View.VISIBLE else View.GONE
                    btnQueue.text = "Queue ($queued)"
                }
            }
        }
    }

    /** "Download video" shortcut: the copied link goes into the link box, ready for "Download". */
    fun pasteClipboard() {
        if (!::input.isInitialized) return
        val text = (activity as? MainActivity)?.clipboardText()
        val link = text?.let { Detector.extractUrl(it) }
        when {
            link == null -> { input.requestFocus(); toast("Copy a video link first, then paste it here") }
            Blocklist.isBlocked(link) -> toast(Blocklist.MESSAGE)
            else -> { input.setText(link); input.setSelection(link.length); toast("Link pasted — tap Download") }
        }
    }

    private val DOMAIN_LIKE = Regex("""^[\w-]+(\.[\w-]+)+(/\S*)?$""")

    private fun submit() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) { toast("Paste a link or type words to search"); return }
        hideKeyboard()
        val isLink = text.contains("://") || (!text.contains(' ') && DOMAIN_LIKE.matches(text))
        val url = if (isLink) Detector.extractUrl(text) else null
        if (url != null) {
            if (Blocklist.isBlocked(url)) { toast(Blocklist.MESSAGE); return }
            input.setText("")
            MainActivity.openShareFlow(requireContext(), url)
            return
        }
        // Web video search in the in-app browser; open a result and tap "Download video"
        val q = URLEncoder.encode(text, "UTF-8")
        BrowserActivity.open(requireContext(), "https://www.google.com/search?q=$q&tbm=vid", "Search")
    }

    private fun hideKeyboard() {
        val imm = requireContext().getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(input.windowToken, 0)
        input.clearFocus()
    }

    private fun toast(s: String) = Toast.makeText(requireContext(), s, Toast.LENGTH_SHORT).show()
}

/** Orange filled button (the default choice) or orange outlined button. */
fun MaterialButton.styleChoice(filled: Boolean) {
    val orange = ContextCompat.getColor(context, R.color.brand)
    if (filled) {
        backgroundTintList = ColorStateList.valueOf(orange)
        setTextColor(ContextCompat.getColor(context, R.color.on_brand))
        strokeWidth = 0
    } else {
        backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        setTextColor(orange)
        strokeColor = ColorStateList.valueOf(orange)
        strokeWidth = (1.5f * resources.displayMetrics.density).toInt().coerceAtLeast(1)
    }
}

/** One bold section title row ("Downloading"), hidden when its section is empty. */
class SectionHeaderAdapter(private val title: String) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    var visible = false
        set(v) {
            if (field == v) return
            field = v
            if (v) notifyItemInserted(0) else notifyItemRemoved(0)
        }

    override fun getItemCount() = if (visible) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val dp = parent.resources.displayMetrics.density
        val tv = TextView(parent.context).apply {
            text = title
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setPadding((10 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        return object : RecyclerView.ViewHolder(tv) {}
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {}
}

// ---------------------------------------------------------------- "Download from" site grid

data class Site(val name: String, val url: String, val color: Int, val letter: String)

/**
 * Our own simple site buttons: a rounded tile with a letter (no logos). Public sites only:
 * no YouTube, no WhatsApp, no adult sites.
 */
class SitesAdapter(private val onClick: (Site) -> Unit) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        val SITES = listOf(
            Site("TikTok", "https://www.tiktok.com/", 0xFF3F3F46.toInt(), "T"),
            Site("Facebook", "https://m.facebook.com/", 0xFF2563EB.toInt(), "F"),
            Site("Instagram", "https://www.instagram.com/", 0xFFC026D3.toInt(), "I"),
            Site("X", "https://x.com/", 0xFF27272A.toInt(), "X"),
            Site("Threads", "https://www.threads.net/", 0xFF52525B.toInt(), "@"),
            Site("Pinterest", "https://www.pinterest.com/", 0xFFDC2626.toInt(), "P"),
            Site("Vimeo", "https://vimeo.com/", 0xFF0891B2.toInt(), "V"),
            Site("Dailymotion", "https://www.dailymotion.com/", 0xFF1D4ED8.toInt(), "D"),
            Site("SoundCloud", "https://m.soundcloud.com/", 0xFFEA580C.toInt(), "S"),
            Site("Likee", "https://likee.video/", 0xFFDB2777.toInt(), "L"),
            Site("Google", "https://www.google.com/", 0xFF15803D.toInt(), "G"),
        )
    }

    /** Short "how to" under the grid while nothing is downloading. */
    var showHint = true
        set(v) { if (field != v) { field = v; notifyItemChanged(0) } }

    override fun getItemCount() = 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val ctx = parent.context
        val dp = ctx.resources.displayMetrics.density
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding((10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt(), 0)
        }
        box.addView(TextView(ctx).apply {
            text = "Download from"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
        })
        val grid = GridLayout(ctx).apply { columnCount = 4 }
        SITES.forEach { site ->
            val cell = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
                isClickable = true
                isFocusable = true
                contentDescription = "Open ${site.name}"
                val ta = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))
                background = ta.getDrawable(0)
                ta.recycle()
                setOnClickListener { onClick(site) }
            }
            cell.addView(TextView(ctx).apply {
                text = site.letter
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 20f
                typeface = Typeface.DEFAULT_BOLD
                background = GradientDrawable().apply { cornerRadius = 16 * dp; setColor(site.color) }
            }, LinearLayout.LayoutParams((52 * dp).toInt(), (52 * dp).toInt()))
            cell.addView(TextView(ctx).apply {
                text = site.name
                gravity = Gravity.CENTER
                textSize = 12f
                maxLines = 1
                setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = (6 * dp).toInt()
            })
            grid.addView(cell, GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED),
                GridLayout.spec(GridLayout.UNDEFINED, 1f),
            ).apply { width = 0 })
        }
        box.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = (8 * dp).toInt()
        })
        box.addView(TextView(ctx).apply {
            tag = "hint"
            setText(R.string.home_hint)
            textSize = 13f
            setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            setPadding(0, (14 * dp).toInt(), 0, (8 * dp).toInt())
        })
        return object : RecyclerView.ViewHolder(box) {}
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        holder.itemView.findViewWithTag<View>("hint")?.visibility = if (showHint) View.VISIBLE else View.GONE
    }
}
