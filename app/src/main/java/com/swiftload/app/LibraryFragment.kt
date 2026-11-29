package com.swiftload.app

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * Play tab ("Downloads"): finished downloads in a 2-column grid, filter chips All / Videos / Music / Files with
 * counts, banner ad under the header and full-width native ads inside the grid (after item 2, then every 6).
 */
class LibraryFragment : Fragment(R.layout.fragment_library) {

    private var filter = 0 // 0 all, 1 videos, 2 music, 3 files
    private var all: List<DownloadItem> = emptyList()
    private lateinit var empty: TextView
    private lateinit var summary: TextView
    private lateinit var chips: ChipGroup
    private lateinit var adSlot: FrameLayout
    private lateinit var list: RecyclerView
    private val chipIds = IntArray(4) { View.generateViewId() }
    private val adapter = LibraryAdapter(
        onClick = { item, sectionItems -> play(item, sectionItems) },
        onLongPress = { ItemActions.showMenu(requireActivity(), it) },
        onShare = { ItemActions.share(requireActivity(), it) },
        onPrivate = { VaultActions.moveDownload(requireActivity(), it) },
    )

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        empty = view.findViewById(R.id.empty)
        summary = view.findViewById(R.id.summary)
        chips = view.findViewById(R.id.chips)
        adSlot = view.findViewById(R.id.adSlot)
        list = view.findViewById(R.id.list)

        val grid = GridLayoutManager(requireContext(), 2)
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) = if (adapter.isAd(position)) 2 else 1 // native ad: full width
        }
        list.layoutManager = grid
        list.adapter = adapter
        list.itemAnimator = null

        listOf("All", "Videos", "Music", "Files").forEachIndexed { i, _ ->
            chips.addView(Chip(requireContext()).apply {
                id = chipIds[i]
                isCheckable = true
                isCheckedIconVisible = false
                isChecked = i == filter
                setEnsureMinTouchTargetSize(true)
                val c = requireContext()
                val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
                val brand = androidx.core.content.ContextCompat.getColor(c, R.color.brand)
                chipBackgroundColor = android.content.res.ColorStateList(states, intArrayOf(brand, android.graphics.Color.TRANSPARENT))
                chipStrokeColor = android.content.res.ColorStateList(states,
                    intArrayOf(brand, androidx.core.content.ContextCompat.getColor(c, R.color.divider)))
                chipStrokeWidth = resources.displayMetrics.density
                setTextColor(android.content.res.ColorStateList(states,
                    intArrayOf(androidx.core.content.ContextCompat.getColor(c, R.color.on_brand),
                        androidx.core.content.ContextCompat.getColor(c, R.color.text_primary))))
                chipCornerRadius = 12 * resources.displayMetrics.density
            })
        }
        chips.setOnCheckedStateChangeListener { _, ids ->
            filter = chipIds.indexOf(ids.firstOrNull() ?: chipIds[0]).coerceAtLeast(0)
            render()
            list.scrollToPosition(0)
        }
        view.findViewById<View>(R.id.btnRefresh).setOnClickListener {
            val app = requireContext().applicationContext as App
            app.appScope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { Thumbs.backfill(app) } }
            render()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    Ads.adsChanged.collect {
                        if (adSlot.childCount == 0 || !Ads.adsAllowed()) Ads.bindBanner(adSlot, requireActivity())
                        adapter.refreshAds()
                    }
                }
                DownloadStore.items.collect { all = it.filter { d -> d.status == Status.DONE && d.fileUri != null }; render() }
            }
        }
    }

    private fun inFilter(item: DownloadItem, f: Int) = when (f) {
        1 -> item.category == Category.VIDEO
        2 -> item.category == Category.AUDIO
        3 -> item.category != Category.VIDEO && item.category != Category.AUDIO
        else -> true
    }

    private fun render() {
        val counts = (0..3).map { f -> all.count { inFilter(it, f) } }
        listOf("All", "Videos", "Music", "Files").forEachIndexed { i, name ->
            chips.findViewById<Chip>(chipIds[i])?.text = "$name (${counts[i]})"
        }
        summary.text = "${counts[1]} Videos · ${counts[2]} Music · ${counts[3]} Files"
        val items = all.filter { inFilter(it, filter) }
        adapter.submit(items)
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        empty.setText(
            when (filter) {
                2 -> R.string.library_empty_music
                3 -> R.string.library_empty_files
                else -> R.string.library_empty_videos
            }
        )
    }

    private fun play(item: DownloadItem, sectionItems: List<DownloadItem>) {
        when (item.category) {
            // Videos / music of the current list become the playlist, so next / previous work
            Category.VIDEO -> sectionItems.filter { it.category == Category.VIDEO }.let { PlayerActivity.playVideos(requireContext(), it, it.indexOf(item).coerceAtLeast(0)) }
            Category.AUDIO -> sectionItems.filter { it.category == Category.AUDIO }.let { PlayerActivity.playMusic(requireContext(), it, it.indexOf(item).coerceAtLeast(0)) }
            else -> ItemActions.open(requireActivity(), item)
        }
    }
}

/** "HD", "720p", "4K" … for videos; "MP3" for music; the file type for other files. */
fun qualityLabel(item: DownloadItem): String? = when (item.category) {
    Category.VIDEO -> when {
        item.videoHeight >= 2000 -> "4K"
        item.videoHeight >= 1000 -> "Full HD"
        item.videoHeight >= 700 -> "HD"
        item.videoHeight > 0 -> "${item.videoHeight}p"
        else -> null
    }
    Category.AUDIO -> (item.mime?.substringAfter('/')?.let { if (it == "mpeg") "mp3" else it } ?: "audio").uppercase().take(5)
    else -> item.title.substringAfterLast('.', "").takeIf { it.length in 1..5 }?.uppercase()
}

/** Finished downloads as cards, with a full-width native ad row after card 2 and then every 6. */
class LibraryAdapter(
    private val onClick: (DownloadItem, List<DownloadItem>) -> Unit,
    private val onLongPress: (DownloadItem) -> Unit,
    private val onShare: (DownloadItem) -> Unit,
    private val onPrivate: (DownloadItem) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private sealed class Row {
        data class Item(val item: DownloadItem) : Row()
        data class Ad(val slot: Int) : Row()
    }

    private var items: List<DownloadItem> = emptyList()
    private var rows: List<Row> = emptyList()
    private val dateFormat = DateFormat.getDateInstance(DateFormat.MEDIUM)

    fun isAd(position: Int) = rows.getOrNull(position) is Row.Ad

    @android.annotation.SuppressLint("NotifyDataSetChanged")
    fun submit(list: List<DownloadItem>) {
        if (list == items) return
        items = list
        val r = mutableListOf<Row>()
        var slot = 0
        list.forEachIndexed { i, item ->
            r += Row.Item(item)
            if (Ads.isNativeSlotAfter(i)) r += Row.Ad(slot++)
        }
        rows = r
        notifyDataSetChanged()
    }

    /** Native ads arrived (or the no-ads hour started): bind the ad rows again. */
    fun refreshAds() = rows.forEachIndexed { i, row -> if (row is Row.Ad) notifyItemChanged(i) }

    class CardVH(v: View) : RecyclerView.ViewHolder(v) {
        val icon: TextView = v.findViewById(R.id.cardIcon)
        val thumb: ImageView = v.findViewById(R.id.cardThumb)
        val play: View = v.findViewById(R.id.cardPlay)
        val quality: TextView = v.findViewById(R.id.cardQuality)
        val duration: TextView = v.findViewById(R.id.cardDuration)
        val title: TextView = v.findViewById(R.id.cardTitle)
        val size: TextView = v.findViewById(R.id.cardSize)
        val share: ImageButton = v.findViewById(R.id.cardShare)
        val private: ImageButton = v.findViewById(R.id.cardPrivate)
    }

    override fun getItemCount() = rows.size
    override fun getItemViewType(position: Int) = if (rows[position] is Row.Ad) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
        if (viewType == 1) {
            object : RecyclerView.ViewHolder(FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }) {}
        } else CardVH(LayoutInflater.from(parent.context).inflate(R.layout.item_library_card, parent, false))

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.Ad -> Ads.bindNative(holder.itemView as FrameLayout, row.slot)
            is Row.Item -> bindCard(holder as CardVH, row.item)
        }
    }

    private fun bindCard(h: CardVH, it: DownloadItem) {
        val media = it.category == Category.VIDEO || it.category == Category.AUDIO
        h.icon.text = emoji(it.category)
        h.title.text = it.title
        h.size.text = listOf(Storage.formatSize(it.sizeBytes), dateFormat.format(Date(it.createdAt)))
            .filter { s -> s.isNotEmpty() }.joinToString(" · ")
        val q = qualityLabel(it)
        h.quality.text = q
        h.quality.visibility = if (q != null) View.VISIBLE else View.GONE
        h.duration.text = formatDuration(it.durationMs)
        h.duration.visibility = if (media && it.durationMs > 0) View.VISIBLE else View.GONE
        h.play.visibility = if (media) View.VISIBLE else View.GONE

        val url = it.thumbnailUrl?.takeUnless { u -> Blocklist.isBlocked(u) }
        if (url == null) { h.thumb.dispose(); h.thumb.setImageDrawable(null) }
        else h.thumb.load(url) { crossfade(true); listener(onError = { _, _ -> h.thumb.setImageDrawable(null) }) }

        h.itemView.setOnClickListener { _ -> onClick(it, items) }
        h.itemView.setOnLongClickListener { _ -> onLongPress(it); true }
        h.share.setOnClickListener { _ -> onShare(it) }
        h.private.setOnClickListener { _ -> onPrivate(it) }
    }
}
