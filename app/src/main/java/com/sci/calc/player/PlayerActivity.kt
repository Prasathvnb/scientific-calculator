package com.sci.calc.player

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.sci.calc.data.Db
import com.sci.calc.security.SecureActivity
import com.sci.calc.vault.Storage
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Built-in media player (Media3 / ExoPlayer) with MX Player-style gestures:
 *  - swipe left / right: rewind / forward
 *  - swipe up / down on the left half: brightness; on the right half: volume
 *  - double-tap left / right: −10 s / +10 s; double-tap centre: play / pause
 *  - long-press: 2× speed while held
 *  - pinch: zoom to fill / fit
 *  - buttons: screen fit (Fit / Crop / Stretch / 16:9-style fill), rotation, screen lock
 * Plays encrypted locked-folder files without decrypting them to storage, normal files
 * and online streams. Remembers where you stopped each video.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : SecureActivity() {

    private var player: ExoPlayer? = null
    private lateinit var view: PlayerView
    private lateinit var indicator: LinearLayout
    private lateinit var indicatorText: TextView
    private lateinit var indicatorBar: ProgressBar
    private lateinit var topBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var fitBtn: TextView
    private lateinit var rotateBtn: TextView
    private lateinit var lockBtn: TextView
    private lateinit var deleteBtn: TextView
    private lateinit var shareBtn: TextView
    private var resumeDialog: androidx.appcompat.app.AlertDialog? = null
    private var askOnNextTransition = false
    private lateinit var unlockBtn: TextView
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val ui = Handler(Looper.getMainLooper())

    private var locked = false
    private var fitMode = 0          // 0 Fit, 1 Crop, 2 Stretch
    private var rotateMode = 0       // 0 Rotate with phone, 1 Landscape, 2 Portrait, 3 Auto (by video shape)
    private var resumeKey: String? = null
    private var holdingSpeed = false
    private var playlist: List<com.sci.calc.data.VaultFile> = emptyList()

    private fun isPlayable(f: com.sci.calc.data.VaultFile) =
        f.mime.startsWith("video") || f.mime.startsWith("audio") || f.name.endsWith(".ts") || f.name.endsWith(".mp4")

    private val prefs by lazy { getSharedPreferences("player", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        fitMode = prefs.getInt("fit", 0)
        rotateMode = prefs.getInt("rotate", 0)

        view = PlayerView(this).apply {
            setShowNextButton(false); setShowPreviousButton(false)
            setShowSubtitleButton(true)
            setShowFastForwardButton(true); setShowRewindButton(true)
            controllerShowTimeoutMs = 3500
            keepScreenOn = true
            setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
                if (!locked && ::topBar.isInitialized) topBar.visibility = v
            })
            setFullscreenButtonClickListener { full ->
                rotateMode = if (full) 1 else 0
                prefs.edit().putInt("rotate", rotateMode).apply()
                applyRotation(announce = true)
            }
        }

        val root = GestureFrame(this)
        root.setBackgroundColor(Color.BLACK)
        root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        buildOverlay(root)
        setContentView(root)

        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        applyFit(announce = false)
        play(savedInstanceState?.getLong("pos") ?: -1L)
    }

    // ------------------------------------------------------------------ overlay UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun pill(): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(18).toFloat(); setColor(0xAA000000.toInt())
    }

    private fun barButton(label: String, click: () -> Unit) = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 13f
        background = pill()
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setOnClickListener { click(); view.showController() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { marginStart = dp(8) }
    }

    private fun buildOverlay(root: FrameLayout) {
        // Small, unobtrusive indicator in the top-right corner for seek / brightness / volume.
        indicator = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(0x8C000000.toInt()) }
            setPadding(dp(10), dp(5), dp(10), dp(5))
            visibility = View.GONE
        }
        indicatorText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f; maxLines = 1 }
        indicatorBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        indicator.addView(indicatorText)
        indicator.addView(indicatorBar, LinearLayout.LayoutParams(dp(56), dp(4)).apply { marginStart = dp(8) })
        root.addView(indicator, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END).apply { setMargins(0, dp(64), dp(16), 0) })

        // Top bar: title + Fit / Rotate / Lock (shown with the controls).
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(0x66000000)
            visibility = View.GONE
        }
        titleView = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 15f; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        topBar.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fitBtn = barButton("Fit") { fitMode = (fitMode + 1) % 3; prefs.edit().putInt("fit", fitMode).apply(); applyFit(true) }
        rotateBtn = barButton("⟳ Rotate") {
            rotateMode = (rotateMode + 1) % 4
            prefs.edit().putInt("rotate", rotateMode).apply()
            applyRotation(announce = true)
        }
        lockBtn = barButton("🔒 Lock") { setLocked(true) }
        deleteBtn = barButton("🗑") { confirmDelete() }.apply { visibility = View.GONE }
        shareBtn = barButton("Share") { shareCurrent() }.apply { visibility = View.GONE }
        topBar.addView(fitBtn); topBar.addView(rotateBtn); topBar.addView(lockBtn); topBar.addView(shareBtn); topBar.addView(deleteBtn)
        root.addView(topBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // Unlock button (only while locked, appears on tap).
        unlockBtn = TextView(this).apply {
            text = "🔓 Tap to unlock"
            setTextColor(Color.WHITE); textSize = 14f
            background = pill()
            setPadding(dp(16), dp(10), dp(16), dp(10))
            visibility = View.GONE
            setOnClickListener { setLocked(false) }
        }
        root.addView(unlockBtn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START).apply { setMargins(dp(20), dp(24), 0, 0) })
    }

    private fun showIndicator(text: String, percent: Int?) {
        indicatorText.text = text
        indicatorBar.visibility = if (percent == null) View.GONE else View.VISIBLE
        percent?.let { indicatorBar.progress = it.coerceIn(0, 100) }
        indicator.visibility = View.VISIBLE
        ui.removeCallbacks(hideIndicator)
    }

    private val hideIndicator = Runnable { indicator.visibility = View.GONE }
    private fun hideIndicatorSoon() { ui.removeCallbacks(hideIndicator); ui.postDelayed(hideIndicator, 400) }

    private fun applyFit(announce: Boolean) {
        val (mode, label) = when (fitMode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM to "Crop"
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL to "Stretch"
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT to "Fit"
        }
        view.resizeMode = mode
        fitBtn.text = "▣ $label"
        if (announce) { showIndicator(label, null); hideIndicatorSoon() }
    }

    private fun applyRotation(announce: Boolean = false) {
        val vs = player?.videoSize
        val landscapeVideo = vs == null || vs.width == 0 || vs.width >= vs.height
        requestedOrientation = when (rotateMode) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            3 -> if (landscapeVideo) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            // Follows the phone, respecting its auto-rotate setting: portrait and landscape both work.
            else -> ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        }
        val label = when (rotateMode) { 1 -> "Landscape"; 2 -> "Portrait"; 3 -> "Auto (video)"; else -> "Rotate with phone" }
        rotateBtn.text = "⟳ " + if (rotateMode == 0) "Rotate" else label
        if (announce) { showIndicator(label, null); hideIndicatorSoon() }
    }

    private fun setLocked(lock: Boolean) {
        locked = lock
        view.useController = !lock
        topBar.visibility = View.GONE
        unlockBtn.visibility = if (lock) View.VISIBLE else View.GONE
        if (lock) {
            view.hideController()
            ui.postDelayed({ if (locked) unlockBtn.visibility = View.GONE }, 2500)
        } else view.showController()
    }

    // ------------------------------------------------------------------ gesture actions

    // Quick repeated taps add up (3 × double-tap = +30 s) and are sent as one seek.
    private var pendingSeek = -1L
    private var pendingDelta = 0L
    private val commitSeek = Runnable {
        if (pendingSeek >= 0) player?.seekTo(pendingSeek)
        pendingSeek = -1L; pendingDelta = 0L
        hideIndicatorSoon()
    }

    private fun seekBy(ms: Long) {
        val p = player ?: return
        val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        val base = if (pendingSeek >= 0) pendingSeek else p.currentPosition
        pendingSeek = (base + ms).coerceIn(0, dur)
        pendingDelta += ms
        showIndicator((if (pendingDelta >= 0) "⏩ " else "⏪ ") + "${abs(pendingDelta) / 1000}s · ${fmt(pendingSeek)}", null)
        ui.removeCallbacks(hideIndicator)
        ui.removeCallbacks(commitSeek)
        ui.postDelayed(commitSeek, 350)
    }

    /** Local files are fast enough to show the picture while swiping. */
    private var isLocal = false
    private var lastPreviewSeek = 0L

    private fun percentOf(pos: Long): Int? {
        val d = player?.duration ?: return null
        return if (d > 0) (pos * 100 / d).toInt() else null
    }

    private fun currentBrightness(): Float {
        val b = window.attributes.screenBrightness
        if (b >= 0) return b
        return runCatching { Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f }.getOrDefault(0.5f)
    }

    private fun setBrightness(v: Float) {
        val lp = window.attributes
        lp.screenBrightness = v.coerceIn(0.01f, 1f)
        window.attributes = lp
        val pct = (lp.screenBrightness * 100).roundToInt()
        showIndicator("☀ $pct%", pct)
    }

    private fun setVolume(v: Int) {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val nv = v.coerceIn(0, max)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, nv, 0)
        showIndicator((if (nv == 0) "🔇 " else "🔊 ") + "$nv", nv * 100 / max)
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
    }

    /**
     * Wraps the player and turns drags into seek / brightness / volume, while plain taps
     * still reach the player's own buttons and seek bar.
     */
    @SuppressLint("ClickableViewAccessibility")
    private inner class GestureFrame(ctx: Context) : FrameLayout(ctx) {
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop * 2
        private var downX = 0f
        private var downY = 0f
        private var mode = 0                 // 0 none, 1 seek, 2 brightness, 3 volume
        private var startPos = 0L
        private var seekTarget = 0L
        private var startBrightness = 0f
        private var startVolume = 0
        private var ignore = false
        private var lastTapSide = 0

        private val taps = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (locked) return false
                val third = width / 3f
                when {
                    e.x < third -> seekBy(-10_000)
                    e.x > width - third -> seekBy(10_000)
                    else -> player?.let { if (it.isPlaying) it.pause() else it.play() }
                }
                lastTapSide = if (e.x < third) -1 else if (e.x > width - third) 1 else 0
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (locked || mode != 0 || ignore) return
                val p = player ?: return
                if (!p.isPlaying) return
                holdingSpeed = true
                p.playbackParameters = PlaybackParameters(2f)
                showIndicator("2×", null)
            }
        })

        private val pinch = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var total = 1f
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean { total = 1f; return true }
            override fun onScale(d: ScaleGestureDetector): Boolean { total *= d.scaleFactor; return true }
            override fun onScaleEnd(d: ScaleGestureDetector) {
                if (locked) return
                if (total > 1.1f && fitMode != 1) { fitMode = 1; applyFit(true) }
                else if (total < 0.9f && fitMode != 0) { fitMode = 0; applyFit(true) }
            }
        })

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (locked) {
                if (ev.actionMasked == MotionEvent.ACTION_UP) {
                    unlockBtn.visibility = View.VISIBLE
                    ui.postDelayed({ if (locked) unlockBtn.visibility = View.GONE }, 2500)
                }
                // Let only the unlock button receive touches.
                val r = android.graphics.Rect()
                unlockBtn.getHitRect(r)
                return if (unlockBtn.visibility == View.VISIBLE && r.contains(ev.x.toInt(), ev.y.toInt()))
                    super.dispatchTouchEvent(ev) else true
            }

            taps.onTouchEvent(ev)
            pinch.onTouchEvent(ev)

            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x; downY = ev.y; mode = 0
                    // Leave the edges for system back gestures, and the bottom for the seek bar.
                    val edge = dp(28)
                    val bottomControls = view.isControllerFullyVisible && ev.y > height - dp(110)
                    val topControls = topBar.visibility == View.VISIBLE && ev.y < topBar.height
                    ignore = ev.x < edge || ev.x > width - edge || bottomControls || topControls
                }
                MotionEvent.ACTION_POINTER_DOWN -> { ignore = true; mode = 0 }
                MotionEvent.ACTION_MOVE -> if (!ignore) {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    // Finger held still (2× speed started), then moved: switch to swiping.
                    if (holdingSpeed) {
                        if (abs(dx) > slop * 2 || abs(dy) > slop * 2) {
                            player?.playbackParameters = PlaybackParameters(prefs.getFloat("speed", 1f))
                            holdingSpeed = false
                            downX = ev.x; downY = ev.y
                        }
                        return true
                    }
                    if (mode == 0 && (abs(dx) > slop || abs(dy) > slop)) {
                        mode = if (abs(dx) > abs(dy)) 1 else if (downX < width / 2f) 2 else 3
                        startPos = player?.currentPosition ?: 0
                        seekTarget = startPos
                        startBrightness = currentBrightness()
                        startVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                        // Take the gesture away from the player's own views.
                        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancel); cancel.recycle()
                        view.hideController()
                    }
                    when (mode) {
                        1 -> {
                            val dur = player?.duration?.takeIf { it > 0 } ?: 0L
                            // Full screen width ≈ 2 minutes (less for short videos).
                            val span = if (dur > 0) minOf(120_000L, maxOf(20_000L, dur / 2)) else 120_000L
                            val delta = (dx / width * span).toLong()
                            seekTarget = (startPos + delta).coerceIn(0, if (dur > 0) dur else Long.MAX_VALUE)
                            val diff = seekTarget - startPos
                            showIndicator((if (diff >= 0) "⏩ +" else "⏪ −") + fmt(abs(diff)) + " · " + fmt(seekTarget), null)
                            // Live preview for downloaded files (throttled so the decoder keeps up).
                            val now = System.currentTimeMillis()
                            if (isLocal && now - lastPreviewSeek > 250) { lastPreviewSeek = now; player?.seekTo(seekTarget) }
                        }
                        2 -> setBrightness(startBrightness - dy / (height * 0.8f))
                        3 -> {
                            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            setVolume(startVolume + (-dy / (height * 0.8f) * max).roundToInt())
                        }
                    }
                    if (mode != 0) return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (holdingSpeed) {
                        player?.playbackParameters = PlaybackParameters(prefs.getFloat("speed", 1f))
                        holdingSpeed = false
                        hideIndicatorSoon()
                        return true
                    }
                    if (mode != 0) {
                        if (mode == 1) player?.seekTo(seekTarget)
                        mode = 0
                        hideIndicatorSoon()
                        return true
                    }
                }
            }
            if (mode != 0) return true
            return super.dispatchTouchEvent(ev)
        }
    }

    // ------------------------------------------------------------------ playback

    private fun play(savedPos: Long) {
        val fileId = intent.getLongExtra(EXTRA_FILE_ID, -1)
        val p: ExoPlayer
        if (fileId >= 0) {
            // Every playable file in the locked folder, so ⏮ / ⏭ move between them.
            playlist = Db.get(this).files().filter { isPlayable(it) }
            val startIndex = playlist.indexOfFirst { it.id == fileId }.takeIf { it >= 0 } ?: run {
                val f = Db.get(this).file(fileId) ?: run { finish(); return }
                playlist = listOf(f); 0
            }
            isLocal = true
            val encFactory = DataSource.Factory { EncryptedDataSource(this) }
            val plainFactory = androidx.media3.datasource.DefaultDataSource.Factory(this)
            val sources = playlist.map { f ->
                val item = MediaItem.Builder().setUri(Storage.uriFor(f.location)).setMediaId(f.id.toString()).build()
                ProgressiveMediaSource.Factory(if (f.encrypted) encFactory else plainFactory, extractors()).createMediaSource(item)
            }
            p = builder().build()
            val f = playlist[startIndex]
            resumeKey = "file_${f.id}"
            titleView.text = f.name
            // After a screen rotation continue silently; otherwise ask (below, once prepared).
            p.setMediaSources(sources, startIndex, if (savedPos > 0) savedPos else 0L)
            view.setShowNextButton(playlist.size > 1)
            view.setShowPreviousButton(playlist.size > 1)
            deleteBtn.visibility = View.VISIBLE
            shareBtn.visibility = View.VISIBLE
        } else {
            val url = intent.getStringExtra(EXTRA_URL) ?: run { finish(); return }
            titleView.text = intent.getStringExtra(EXTRA_TITLE) ?: Uri.parse(url).lastPathSegment ?: "Video"
            resumeKey = "url_" + url.substringBefore('?').hashCode()
            val headers = HashMap<String, String>()
            intent.getStringExtra(EXTRA_REFERER)?.let { headers["Referer"] = it }
            android.webkit.CookieManager.getInstance().getCookie(url)?.let { headers["Cookie"] = it }
            val http = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setDefaultRequestProperties(headers)
            intent.getStringExtra(EXTRA_UA)?.let { http.setUserAgent(it) }
            val lower = url.lowercase()
            val item = MediaItem.Builder().setUri(Uri.parse(url)).apply {
                when {
                    lower.contains(".m3u8") -> setMimeType(MimeTypes.APPLICATION_M3U8)
                    lower.contains(".mpd") -> setMimeType(MimeTypes.APPLICATION_MPD)
                }
            }.build()
            p = builder().setMediaSourceFactory(DefaultMediaSourceFactory(http, extractors())).build()
            p.setMediaItem(item)
        }
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Toast.makeText(this@PlayerActivity, "Can't play: " + error.errorCodeName, Toast.LENGTH_LONG).show()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (rotateMode == 3) applyRotation()
            }

            override fun onPlaybackParametersChanged(params: PlaybackParameters) {
                // Remember a speed chosen in the player's settings (not the temporary 2× hold).
                if (!holdingSpeed) prefs.edit().putFloat("speed", params.speed).apply()
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) resumeKey?.let { prefs.edit().remove(it).apply() }
            }

            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                // Leaving one video for another (⏮ / ⏭ or it finished): remember where it was left.
                if (old.mediaItemIndex == new.mediaItemIndex) return
                val oldId = old.mediaItem?.mediaId ?: return
                val key = "file_$oldId"
                if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) prefs.edit().remove(key).apply()
                else if (old.positionMs > 5_000) prefs.edit().putLong(key, old.positionMs).apply()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val id = mediaItem?.mediaId?.toLongOrNull() ?: return
                val f = playlist.firstOrNull { it.id == id } ?: return
                resumeKey = "file_${f.id}"
                titleView.text = f.name
                val userMove = reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || askOnNextTransition
                askOnNextTransition = false
                if (!userMove) return
                val pos = prefs.getLong(resumeKey!!, 0L)
                if (pos > 5_000) askResume(pos)
            }
        })
        // Seek to the nearest keyframe: near-instant jumps instead of decoding to the exact frame.
        p.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
        view.player = p
        p.playbackParameters = PlaybackParameters(prefs.getFloat("speed", 1f))
        p.prepare()

        player = p
        if (savedPos > 0 && fileId < 0) p.seekTo(savedPos)
        p.playWhenReady = true
        // Ask "Resume or start over?" if this video was left part-way (not after a rotation).
        if (savedPos < 0) {
            val remembered = resumeKey?.let { prefs.getLong(it, 0L) } ?: 0L
            if (remembered > 5_000) askResume(remembered)
        }
        applyRotation()
    }

    /** Pauses and asks whether to continue from [pos] or play from the beginning. */
    private fun askResume(pos: Long) {
        val p = player ?: return
        val key = resumeKey
        p.pause()
        resumeDialog?.dismiss()
        resumeDialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(titleView.text)
            .setMessage("You stopped at ${fmt(pos)}.")
            .setPositiveButton("Resume") { _, _ -> p.seekTo(pos); p.play() }
            .setNegativeButton("Start over") { _, _ ->
                key?.let { prefs.edit().remove(it).apply() }
                p.seekTo(0); p.play()
            }
            .setOnCancelListener { p.seekTo(pos); p.play() }
            .show()
    }

    /** Shares the video that's playing with another app. */
    private fun shareCurrent() {
        val p = player ?: return
        val id = p.currentMediaItem?.mediaId?.toLongOrNull() ?: return
        val f = playlist.firstOrNull { it.id == id } ?: return
        p.pause()
        com.sci.calc.vault.VaultShare.share(this, f)
    }

    /** Deletes the video that's playing (after confirming) and moves on to the next one. */
    private fun confirmDelete() {
        val p = player ?: return
        val idx = p.currentMediaItemIndex
        val id = p.currentMediaItem?.mediaId?.toLongOrNull() ?: return
        val f = playlist.firstOrNull { it.id == id } ?: return
        val wasPlaying = p.isPlaying
        p.pause()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Delete video?")
            .setMessage("\"${f.name}\" will be permanently deleted.")
            .setPositiveButton("Delete") { _, _ ->
                Storage.delete(this, f)
                Db.get(this).deleteFile(f.id)
                prefs.edit().remove("file_${f.id}").apply()
                playlist = playlist.filter { it.id != f.id }
                if (playlist.isEmpty()) {
                    Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show()
                    resumeKey = null
                    finish()
                    return@setPositiveButton
                }
                askOnNextTransition = true
                p.play()   // the resume question (if any) pauses it again
                p.removeMediaItem(idx)
                view.setShowNextButton(playlist.size > 1)
                view.setShowPreviousButton(playlist.size > 1)
                Toast.makeText(this, "Deleted. Playing next video.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel") { _, _ -> if (wasPlaying) p.play() }
            .setOnCancelListener { if (wasPlaying) p.play() }
            .show()
    }

    private fun builder() = ExoPlayer.Builder(this, androidx.media3.exoplayer.DefaultRenderersFactory(this),
        DefaultMediaSourceFactory(this, extractors()))
        .setSeekBackIncrementMs(10_000)
        .setSeekForwardIncrementMs(10_000)
        .setLoadControl(
            androidx.media3.exoplayer.DefaultLoadControl.Builder()
                // min buffer, max buffer, buffer needed to start, buffer needed after a stall/seek
                .setBufferDurationsMs(15_000, 60_000, 700, 1_500)
                .setBackBuffer(30_000, true)
                .build()
        )

    /** Seek inside files that have no index (e.g. .ts from streams) by estimating from bitrate. */
    private fun extractors() = androidx.media3.extractor.DefaultExtractorsFactory()
        .setConstantBitrateSeekingEnabled(true)

    private fun savePosition() {
        if (playlist.isNotEmpty()) {
            val id = player?.currentMediaItem?.mediaId?.toLongOrNull()
            if (id != null) resumeKey = "file_$id"
        }
        val p = player ?: return
        val key = resumeKey ?: return
        val pos = p.currentPosition
        val dur = p.duration
        if (dur > 0 && pos > dur - 10_000) prefs.edit().remove(key).apply()
        else if (pos > 5_000) prefs.edit().putLong(key, pos).apply()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        player?.let { outState.putLong("pos", it.currentPosition) }
    }

    override fun onStop() {
        super.onStop()
        savePosition()
        player?.pause()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_FILE_ID = "file_id"
        const val EXTRA_URL = "url"
        const val EXTRA_REFERER = "referer"
        const val EXTRA_UA = "ua"
        const val EXTRA_TITLE = "title"
    }
}
