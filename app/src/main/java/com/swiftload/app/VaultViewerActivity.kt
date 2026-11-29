package com.swiftload.app

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Viewer inside the Private vault. FLAG_SECURE (no screenshots, blank in recent apps), no ads.
 *  - Photos: swipe between photos, pinch / double-tap zoom (decrypted in memory only).
 *  - Videos / audio: Media3 player decrypting while it plays (nothing written to disk), previous / next.
 *  - PDF: android.graphics.pdf.PdfRenderer on a temporary decrypted copy that is deleted when the viewer closes.
 */
@OptIn(UnstableApi::class)
class VaultViewerActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_IDS = "ids"
        private const val EXTRA_INDEX = "index"

        /** Opens [items][index]; the list is narrowed to what this viewer can show next to it (photos / media / one PDF). */
        fun open(context: Context, items: List<VaultItem>, index: Int) = context.startActivity(
            Intent(context, VaultViewerActivity::class.java)
                .putStringArrayListExtra(EXTRA_IDS, ArrayList(items.map { it.id }))
                .putExtra(EXTRA_INDEX, index)
        )

        fun canView(item: VaultItem) = item.isImage || item.isVideo || item.isAudio || item.isPdf
    }

    private var player: ExoPlayer? = null
    private lateinit var items: List<VaultItem>
    private var index = 0
    private lateinit var playerView: PlayerView
    private lateinit var pager: ViewPager2
    private lateinit var pdfList: RecyclerView
    private lateinit var title: TextView
    private var pdfFile: File? = null
    private var pdfRenderer: PdfRenderer? = null
    private var pdfPfd: ParcelFileDescriptor? = null
    private val pdfLock = Mutex()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (!VaultLock.unlocked.value) { finish(); return }
        setContentView(R.layout.activity_vault_viewer)
        playerView = findViewById(R.id.playerView)
        pager = findViewById(R.id.photoPager)
        pdfList = findViewById(R.id.pdfList)
        title = findViewById(R.id.viewerTitle)
        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnPrev).setOnClickListener { showMedia(index - 1) }
        findViewById<View>(R.id.btnNext).setOnClickListener { showMedia(index + 1) }

        val all = Vault.items.value.associateBy { it.id }
        val given = intent.getStringArrayListExtra(EXTRA_IDS).orEmpty().mapNotNull { all[it] }
        val start = given.getOrNull(intent.getIntExtra(EXTRA_INDEX, 0)) ?: run { finish(); return }

        // Locked (app went to background / 1 minute idle) -> close right away
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) { VaultLock.unlocked.collect { if (!it) finish() } }
        }
        when {
            start.isImage -> showPhotos(given.filter { it.isImage }, start)
            start.isVideo || start.isAudio -> {
                items = given.filter { it.isVideo || it.isAudio }
                showMedia(items.indexOf(start))
            }
            start.isPdf -> showPdf(start)
            else -> finish()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        VaultLock.touch()
        return super.dispatchTouchEvent(ev)
    }

    // ---------------------------------------------------------------- photos

    private fun showPhotos(photos: List<VaultItem>, start: VaultItem) {
        items = photos
        findViewById<View>(R.id.btnPrev).visibility = View.GONE
        findViewById<View>(R.id.btnNext).visibility = View.GONE
        pager.visibility = View.VISIBLE
        val max = maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels).coerceAtMost(2560)
        pager.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = photos.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = object : RecyclerView.ViewHolder(
                ZoomImageView(parent.context).apply {
                    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    contentDescription = "Private photo"
                }
            ) {}
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val iv = holder.itemView as ZoomImageView
                val item = photos[position]
                iv.tag = item.id
                iv.setImageDrawable(null)
                Vault.thumbCache.get(item.id)?.let { iv.setImageBitmap(it) } // sharp picture follows
                lifecycleScope.launch {
                    val bmp = runCatching { Vault.image(this@VaultViewerActivity, item, max) }.getOrNull()
                    if (iv.tag == item.id && bmp != null) iv.setImageBitmap(bmp)
                }
            }
        }
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                index = position
                title.text = "${photos[position].name}  (${position + 1}/${photos.size})"
            }
        })
        pager.setCurrentItem(photos.indexOf(start).coerceAtLeast(0), false)
    }

    // ---------------------------------------------------------------- video / audio

    private fun showMedia(i: Int) {
        if (i !in items.indices) return
        index = i
        val item = items[i]
        title.text = item.name
        findViewById<View>(R.id.btnPrev).visibility = if (i > 0) View.VISIBLE else View.INVISIBLE
        findViewById<View>(R.id.btnNext).visibility = if (i < items.lastIndex) View.VISIBLE else View.INVISIBLE
        releasePlayer()
        playerView.visibility = View.VISIBLE
        val factory = DataSource.Factory { VaultDataSource(applicationContext) }
        val p = ExoPlayer.Builder(this).build()
        p.setMediaSource(
            ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(Uri.parse("vault://${item.id}")))
        )
        p.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                // A playing video is not "idle": the 1-minute auto-lock waits
                VaultLock.setBusy("viewer-play", isPlaying)
                VaultPlayback.isPlaying = isPlaying
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && index < items.lastIndex) showMedia(index + 1)
            }
        })
        p.prepare()
        p.playWhenReady = true
        player = p
        playerView.player = p
        playerView.defaultArtwork = null
        if (item.isAudio) {
            playerView.setControllerShowTimeoutMs(0)
            playerView.showController()
            lifecycleScope.launch {
                Vault.thumb(this@VaultViewerActivity, item)?.let { playerView.defaultArtwork = BitmapDrawable(resources, it) }
            }
        } else playerView.setControllerShowTimeoutMs(3000)
        playerView.setFullscreenButtonClickListener { full ->
            requestedOrientation = if (full) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private fun releasePlayer() {
        playerView.player = null
        player?.release()
        player = null
        VaultLock.setBusy("viewer-play", false)
        VaultPlayback.isPlaying = false
    }

    // ---------------------------------------------------------------- PDF

    private fun showPdf(item: VaultItem) {
        items = listOf(item)
        title.text = item.name
        findViewById<View>(R.id.btnPrev).visibility = View.GONE
        findViewById<View>(R.id.btnNext).visibility = View.GONE
        pdfList.visibility = View.VISIBLE
        pdfList.layoutManager = LinearLayoutManager(this)
        lifecycleScope.launch {
            val renderer = runCatching {
                withContext(Dispatchers.IO) {
                    val f = Vault.decryptToTemp(this@VaultViewerActivity, item)
                    pdfFile = f
                    val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
                    pdfPfd = pfd
                    PdfRenderer(pfd)
                }
            }.getOrNull()
            if (renderer == null) { toast("This PDF can't be shown"); finish(); return@launch }
            pdfRenderer = renderer
            title.text = "${item.name}  (${renderer.pageCount} pages)"
            pdfList.adapter = PdfPageAdapter(renderer)
        }
    }

    private inner class PdfPageAdapter(private val renderer: PdfRenderer) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = renderer.pageCount
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = object : RecyclerView.ViewHolder(
            ImageView(parent.context).apply {
                val dp = resources.displayMetrics.density
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.widthPixels * 1.41f).toInt()).apply {
                    setMargins(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
                }
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(Color.WHITE)
                contentDescription = "PDF page"
            }
        ) {}

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val iv = holder.itemView as ImageView
            iv.tag = position
            iv.setImageDrawable(null)
            val width = resources.displayMetrics.widthPixels
            lifecycleScope.launch {
                val bmp = pdfLock.withLock {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            // PdfRenderer can only have one page open at a time
                            renderer.openPage(position).use { p ->
                                val h = (width.toFloat() * p.height / p.width).toInt().coerceAtLeast(1)
                                Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888).also { b ->
                                    b.eraseColor(Color.WHITE)
                                    p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                }
                            }
                        }.getOrNull()
                    }
                }
                if (iv.tag == position && bmp != null) {
                    iv.layoutParams = iv.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
                    iv.setImageBitmap(bmp)
                }
            }
        }
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        if (::playerView.isInitialized) releasePlayer()
        runCatching { pdfRenderer?.close() }
        runCatching { pdfPfd?.close() }
        // The decrypted PDF copy is removed as soon as the viewer closes
        pdfFile?.parentFile?.let { runCatching { it.deleteRecursively() } }
        super.onDestroy()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}

/** True while a vault video / song plays (no interstitial ads during playback). */
object VaultPlayback {
    @Volatile var isPlaying = false
}

/** Media3 DataSource that decrypts a vault file chunk by chunk ("vault://<id>"), with seeking. */
@OptIn(UnstableApi::class)
class VaultDataSource(private val context: Context) : BaseDataSource(false) {
    private var reader: VaultCrypto.Reader? = null
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        val id = dataSpec.uri.host ?: throw java.io.IOException("Bad vault uri")
        val item = Vault.items.value.firstOrNull { it.id == id } ?: throw java.io.FileNotFoundException("Not in vault")
        val r = Vault.reader(context, item)
        reader = r
        position = dataSpec.position
        if (position > r.size) throw androidx.media3.datasource.DataSourceException(androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else r.size - position
        transferStarted(dataSpec)
        opened = true
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val r = reader ?: return C.RESULT_END_OF_INPUT
        val n = r.read(position, buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (n < 0) return C.RESULT_END_OF_INPUT
        position += n
        remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        reader?.let { runCatching { it.close() }; reader = null }
        if (opened) { opened = false; transferEnded() }
    }
}
