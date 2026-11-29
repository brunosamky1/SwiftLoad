package com.swiftload.app

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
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
import kotlinx.coroutines.launch

/**
 * Viewer inside the Private vault: video / music player (Media3, decrypting while it plays — nothing is
 * written to disk) and photo viewer. FLAG_SECURE: no screenshots, blank in recent apps. No ads here.
 */
@OptIn(UnstableApi::class)
class VaultViewerActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_IDS = "ids"
        private const val EXTRA_INDEX = "index"

        fun open(context: Context, items: List<VaultItem>, index: Int) = context.startActivity(
            Intent(context, VaultViewerActivity::class.java)
                .putStringArrayListExtra(EXTRA_IDS, ArrayList(items.map { it.id }))
                .putExtra(EXTRA_INDEX, index)
        )
    }

    private var player: ExoPlayer? = null
    private lateinit var items: List<VaultItem>
    private var index = 0
    private lateinit var playerView: PlayerView
    private lateinit var photo: ImageView
    private lateinit var title: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (!VaultLock.unlocked.value) { finish(); return }
        setContentView(R.layout.activity_vault_viewer)
        playerView = findViewById(R.id.playerView)
        photo = findViewById(R.id.photo)
        title = findViewById(R.id.viewerTitle)
        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnPrev).setOnClickListener { show(index - 1) }
        findViewById<View>(R.id.btnNext).setOnClickListener { show(index + 1) }

        val all = Vault.items.value.associateBy { it.id }
        items = intent.getStringArrayListExtra(EXTRA_IDS).orEmpty().mapNotNull { all[it] }
            .filter { it.isImage || it.isVideo || it.isAudio }
        if (items.isEmpty()) { finish(); return }

        // Locked (app went to background / 1 minute idle) -> close right away
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) { VaultLock.unlocked.collect { if (!it) finish() } }
        }
        show(intent.getIntExtra(EXTRA_INDEX, 0))
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        VaultLock.touch()
        return super.dispatchTouchEvent(ev)
    }

    private fun show(i: Int) {
        if (i !in items.indices) return
        index = i
        val item = items[i]
        title.text = item.name
        findViewById<View>(R.id.btnPrev).visibility = if (i > 0) View.VISIBLE else View.INVISIBLE
        findViewById<View>(R.id.btnNext).visibility = if (i < items.lastIndex) View.VISIBLE else View.INVISIBLE
        releasePlayer()
        if (item.isImage) {
            playerView.visibility = View.GONE
            photo.visibility = View.VISIBLE
            photo.setImageDrawable(null)
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            val max = maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels).coerceAtMost(2560)
            lifecycleScope.launch {
                val bmp = runCatching { Vault.image(this@VaultViewerActivity, item, max) }.getOrNull()
                if (index != i) return@launch
                if (bmp == null) toast("This picture can't be shown") else photo.setImageBitmap(bmp)
            }
        } else {
            photo.visibility = View.GONE
            playerView.visibility = View.VISIBLE
            play(item)
        }
    }

    private fun play(item: VaultItem) {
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
                if (state == Player.STATE_ENDED && index < items.lastIndex) show(index + 1)
            }
        })
        p.prepare()
        p.playWhenReady = true
        player = p
        playerView.player = p
        if (item.isAudio) {
            playerView.setControllerShowTimeoutMs(0)
            playerView.showController()
            lifecycleScope.launch {
                Vault.thumb(this@VaultViewerActivity, item)?.let { playerView.defaultArtwork = BitmapDrawable(resources, it) }
            }
        }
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

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        if (::playerView.isInitialized) releasePlayer()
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
