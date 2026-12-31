package com.cleantv.signage

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity(), RemoteCallbacks {

    private lateinit var videoView: VideoView
    private lateinit var imageViewA: ImageView
    private lateinit var imageViewB: ImageView
    private lateinit var emptyContainer: FrameLayout
    private lateinit var liveIpText: TextView
    private lateinit var splashOverlay: LinearLayout
    private lateinit var clockTime: TextView
    private lateinit var ipBannerOverlay: TextView
    private lateinit var bottomContainer: LinearLayout
    private lateinit var tickerBar: FrameLayout
    private lateinit var tickerText: TextView
    private lateinit var clientQrCard: LinearLayout
    private lateinit var clientQrImage: ImageView
    private lateinit var clientQrTextBox: LinearLayout
    private lateinit var clientShopName: TextView
    private lateinit var clientQrCaption: TextView

    private lateinit var uploadServer: LocalUploadServer
    private lateinit var audioManager: AudioManager
    private var mediaPlayerRef: MediaPlayer? = null
    private var tickerAnimator: ObjectAnimator? = null
    private var lastTickerConfig = ""
    private var playlist: List<File> = emptyList()
    private var currentIndex = 0
    private var splashDone = false
    private var isPausedState = false
    private var lastQrPayload = ""
    private var useImageA = true

    private val handler = Handler(Looper.getMainLooper())
    private var centerTapCount = 0
    private val resetTapRunnable = Runnable { centerTapCount = 0 }
    private var backTapCount = 0
    private val resetBackRunnable = Runnable { backTapCount = 0 }
    private var lastKnownIp = ""
    private val hideIpBannerRunnable = Runnable { hideIpBanner() }
    private val ipWatchRunnable = object : Runnable {
        override fun run() {
            val ip = uploadServer.getLocalIpAddress()
            if (ip != "TV-IP" && ip.isNotEmpty() && ip != lastKnownIp) {
                lastKnownIp = ip
                if (playlist.isEmpty()) updateEmptyIpBanner()
                if (splashDone && playlist.isNotEmpty()) showIpBanner(10_000L)
            }
            handler.postDelayed(this, 5_000)
        }
    }
    private val nextSlideRunnable = Runnable { if (!isPausedState) playNext() }
    private val clockRunnable = object : Runnable {
        override fun run() {
            updateClock()
            handler.postDelayed(this, 15_000)
        }
    }
    private val usbScanRunnable = object : Runnable {
        override fun run() {
            val updated = SignagePrefs.getCombinedPlaylist(this@MainActivity)
            if (updated.map { it.absolutePath } != playlist.map { it.absolutePath }) {
                playlist = updated
                if (splashDone && videoView.visibility == View.GONE && imageViewA.visibility == View.GONE && imageViewB.visibility == View.GONE) {
                    currentIndex = 0
                    playCurrent()
                }
            }
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        videoView = findViewById(R.id.videoView)
        imageViewA = findViewById(R.id.imageViewA)
        imageViewB = findViewById(R.id.imageViewB)
        emptyContainer = findViewById(R.id.emptyContainer)
        liveIpText = findViewById(R.id.liveIpText)
        splashOverlay = findViewById(R.id.splashOverlay)
        clockTime = findViewById(R.id.clockTime)
        ipBannerOverlay = findViewById(R.id.ipBannerOverlay)
        bottomContainer = findViewById(R.id.bottomContainer)
        tickerBar = findViewById(R.id.tickerBar)
        tickerText = findViewById(R.id.tickerText)
        clientQrCard = findViewById(R.id.clientQrCard)
        clientQrImage = findViewById(R.id.clientQrImage)
        clientQrTextBox = findViewById(R.id.clientQrTextBox)
        clientShopName = findViewById(R.id.clientShopName)
        clientQrCaption = findViewById(R.id.clientQrCaption)

        KioskGuard.kioskActive = true
        try {
            val svc = Intent(this, KeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
        } catch (_: Exception) {}
        enterImmersiveMode()
        try { startLockTask() } catch (_: Exception) {}

        uploadServer = LocalUploadServer(this, port = 8080, callbacks = this)
        uploadServer.start()

        playlist = SignagePrefs.getCombinedPlaylist(this)
        applyUiSettings()
        updateClock()

        splashOverlay.visibility = View.VISIBLE
        handler.postDelayed({
            splashDone = true
            splashOverlay.animate()
                .alpha(0f)
                .setDuration(500L)
                .withEndAction {
                    splashOverlay.visibility = View.GONE
                    splashOverlay.alpha = 1f
                }
                .start()
            playCurrent()
            val initIp = uploadServer.getLocalIpAddress()
            if (initIp != "TV-IP" && initIp.isNotEmpty()) {
                lastKnownIp = initIp
                if (playlist.isNotEmpty()) showIpBanner(10_000L)
            }
        }, 3000)
    }

    override fun onStateChanged() {
        applyUiSettings()
        applyMuteState()
        val updated = SignagePrefs.getCombinedPlaylist(this)
        val changed = updated.map { it.absolutePath } != playlist.map { it.absolutePath }
        playlist = updated
        if (splashDone && (changed || playlist.isEmpty())) {
            currentIndex = 0
            isPausedState = false
            playCurrent()
        }
    }

    override fun onRemoteCommand(cmd: String) {
        if (!splashDone) return
        when (cmd) {
            "next" -> { isPausedState = false; playNext() }
            "prev" -> { isPausedState = false; playPrev() }
            "toggle" -> {
                if (playlist.isEmpty()) return
                if (isPausedState) {
                    isPausedState = false
                    if (videoView.visibility == View.VISIBLE) videoView.start()
                    else handler.postDelayed(nextSlideRunnable, SignagePrefs.getImageSeconds(this) * 1000L)
                } else {
                    isPausedState = true
                    if (videoView.visibility == View.VISIBLE && videoView.isPlaying) videoView.pause()
                    handler.removeCallbacks(nextSlideRunnable)
                }
            }
            "openAccessibility" -> openAccessibilitySettings()
            "openOverlay" -> openOverlaySettings()
            "exitApp" -> exitKioskApp()
        }
    }

    private fun openAccessibilitySettings() {
        KioskGuard.allowSettingsFor(120_000L)
        try { stopLockTask() } catch (_: Exception) {}
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            } catch (_: Exception) {
                Toast.makeText(this, "Accessibility সেটিংস পাওয়া যায়নি", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openOverlaySettings() {
        KioskGuard.allowSettingsFor(120_000L)
        try { stopLockTask() } catch (_: Exception) {}
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            } else {
                Intent(Settings.ACTION_SETTINGS)
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            } catch (_: Exception) {}
        }
    }

    private fun exitKioskApp() {
        KioskGuard.kioskActive = false
        try { stopService(Intent(this, KeepAliveService::class.java)) } catch (_: Exception) {}
        try { stopLockTask() } catch (_: Exception) {}
        finish()
    }

    override fun getNowPlayingName(): String {
        if (playlist.isEmpty() || currentIndex !in playlist.indices) return "কিছুই চলছে না"
        val f = playlist[currentIndex]
        val src = if (f.absolutePath.startsWith(SignagePrefs.adsDir(this).absolutePath)) "" else " [USB]"
        return f.name + src
    }

    override fun getNowPlayingFile(): File? {
        if (playlist.isEmpty() || currentIndex !in playlist.indices) return null
        val f = playlist[currentIndex]
        return if (f.exists()) f else null
    }

    override fun isPaused(): Boolean = isPausedState

    override fun setVolumePercent(percent: Int) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = ((max * percent) / 100.0).toInt().coerceIn(0, max)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
    }

    override fun getVolumePercent(): Int {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        return ((cur * 100.0) / max).toInt().coerceIn(0, 100)
    }

    override fun onResume() {
        super.onResume()
        KioskGuard.allowSettingsUntilMs = 0L
        enterImmersiveMode()
        handler.post(clockRunnable)
        handler.post(usbScanRunnable)
        handler.post(ipWatchRunnable)
        applyUiSettings()
        if (splashDone && !isPausedState && playlist.isNotEmpty() && videoView.visibility == View.VISIBLE && !videoView.isPlaying) {
            playCurrent()
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(clockRunnable)
        handler.removeCallbacks(usbScanRunnable)
        handler.removeCallbacks(ipWatchRunnable)
        stopTickerAnimation()
    }

    override fun onStop() {
        super.onStop()
        if (KioskGuard.kioskActive && !KioskGuard.isSettingsAllowed()) {
            val canOverlay = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
            if (canOverlay) {
                handler.postDelayed({
                    if (KioskGuard.kioskActive && !KioskGuard.isSettingsAllowed()) {
                        try {
                            startActivity(Intent(this, MainActivity::class.java).apply {
                                addFlags(
                                    Intent.FLAG_ACTIVITY_NEW_TASK
                                        or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                                        or Intent.FLAG_ACTIVITY_SINGLE_TOP
                                )
                            })
                        } catch (_: Exception) {}
                    }
                }, 1200L)
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersiveMode()
    }

    override fun onDestroy() {
        stopTickerAnimation()
        handler.removeCallbacksAndMessages(null)
        uploadServer.stop()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Blocked in kiosk mode; press BACK 3 times to show live IP, OK 10 times to exit
        backTapCount++
        handler.removeCallbacks(resetBackRunnable)
        handler.postDelayed(resetBackRunnable, 3000)
        if (backTapCount >= 3) {
            backTapCount = 0
            showIpBanner(6_000L)
        }
    }

    private fun showIpBanner(durationMs: Long) {
        val ip = uploadServer.getLocalIpAddress()
        val text = if (ip != "TV-IP" && ip.isNotEmpty()) {
            "📶  http://$ip:8080   •   PIN: ${SignagePrefs.DEFAULT_PIN}"
        } else {
            "Wi-Fi কানেক্ট করা নেই"
        }
        ipBannerOverlay.text = text
        ipBannerOverlay.bringToFront()
        if (splashOverlay.visibility == View.VISIBLE) splashOverlay.bringToFront()
        ipBannerOverlay.animate().cancel()
        ipBannerOverlay.visibility = View.VISIBLE
        ipBannerOverlay.animate().alpha(1f).setDuration(250L).start()
        handler.removeCallbacks(hideIpBannerRunnable)
        handler.postDelayed(hideIpBannerRunnable, durationMs)
    }

    private fun hideIpBanner() {
        ipBannerOverlay.animate().alpha(0f).setDuration(300L)
            .withEndAction { ipBannerOverlay.visibility = View.GONE }
            .start()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER
            || keyCode == KeyEvent.KEYCODE_ENTER
            || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        ) {
            centerTapCount++
            handler.removeCallbacks(resetTapRunnable)
            handler.postDelayed(resetTapRunnable, 3500)
            if (centerTapCount in 5..9) {
                val left = 10 - centerTapCount
                Toast.makeText(this, "আর $left বার OK চাপুন...", Toast.LENGTH_SHORT).show()
            } else if (centerTapCount >= 10) {
                centerTapCount = 0
                exitKioskApp()
                return true
            }
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
            onBackPressed()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private fun stopTickerAnimation() {
        tickerAnimator?.cancel()
        tickerAnimator = null
    }

    private fun startTickerAnimation(text: String, speed: String) {
        val cfg = "$text|$speed"
        if (cfg == lastTickerConfig && tickerAnimator?.isRunning == true) return
        lastTickerConfig = cfg
        stopTickerAnimation()

        tickerText.text = text
        tickerBar.post {
            if (tickerBar.visibility != View.VISIBLE) return@post
            val barW = tickerBar.width.toFloat().coerceAtLeast(resources.displayMetrics.widthPixels.toFloat())
            tickerText.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val txtW = tickerText.measuredWidth.toFloat().coerceAtLeast(100f)
            val totalDist = barW + txtW
            val pxPerSec = when (speed) {
                "slow" -> 55f
                "fast" -> 150f
                else -> 95f
            }
            val durationMs = ((totalDist / pxPerSec) * 1000f).toLong().coerceIn(4000L, 60000L)

            tickerAnimator = ObjectAnimator.ofFloat(tickerText, "translationX", barW, -txtW).apply {
                duration = durationMs
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
                interpolator = LinearInterpolator()
                start()
            }
        }
    }

    private fun applyQrLayout() {
        val sizePx = dpToPx(SignagePrefs.getQrSizeDp(this))
        clientQrImage.layoutParams = clientQrImage.layoutParams.apply {
            width = sizePx
            height = sizePx
        }

        val showText = SignagePrefs.isQrShowText(this)
        val shop = SignagePrefs.getShopName(this).trim()
        val cap = SignagePrefs.getQrCaption(this).trim()
        if (showText) {
            clientShopName.text = shop
            clientShopName.visibility = if (shop.isNotEmpty()) View.VISIBLE else View.GONE
            clientQrCaption.text = if (cap.isNotEmpty()) cap else "স্ক্যান করুন"
            clientQrTextBox.visibility = View.VISIBLE
        } else {
            clientQrTextBox.visibility = View.GONE
        }

        val lp = RelativeLayout.LayoutParams(
            RelativeLayout.LayoutParams.WRAP_CONTENT,
            RelativeLayout.LayoutParams.WRAP_CONTENT
        )
        val m = dpToPx(14)
        val tickerH = if (tickerBar.visibility == View.VISIBLE) dpToPx(50) else dpToPx(12)
        val badgeClearBottom = tickerH + dpToPx(48)

        when (SignagePrefs.getQrPos(this)) {
            "top-left" -> {
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP)
                lp.addRule(RelativeLayout.ALIGN_PARENT_START)
                lp.setMargins(m, m, m, m)
            }
            "top-center" -> {
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP)
                lp.addRule(RelativeLayout.CENTER_HORIZONTAL)
                lp.setMargins(m, m, m, m)
            }
            "top-right" -> {
                lp.addRule(RelativeLayout.ALIGN_PARENT_TOP)
                lp.addRule(RelativeLayout.ALIGN_PARENT_END)
                val clockClearTop = if (clockTime.visibility == View.VISIBLE) dpToPx(64) else m
                lp.setMargins(m, clockClearTop, m, m)
            }
            "bottom-center" -> {
                lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                lp.addRule(RelativeLayout.CENTER_HORIZONTAL)
                lp.setMargins(m, m, m, tickerH)
            }
            "bottom-right" -> {
                lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                lp.addRule(RelativeLayout.ALIGN_PARENT_END)
                lp.setMargins(m, m, m, badgeClearBottom)
            }
            else -> { // bottom-left (default)
                lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                lp.addRule(RelativeLayout.ALIGN_PARENT_START)
                lp.setMargins(m, m, m, tickerH)
            }
        }
        clientQrCard.layoutParams = lp
    }

    private fun applyUiSettings() {
        clockTime.visibility = if (SignagePrefs.isClockEnabled(this)) View.VISIBLE else View.GONE
        clockTime.textSize = SignagePrefs.getClockSizeSp(this).toFloat()

        val tickerOn = SignagePrefs.isTickerEnabled(this)
        val tText = SignagePrefs.getTickerText(this).trim()
        val tSpeed = SignagePrefs.getTickerSpeed(this)
        if (tickerOn && tText.isNotEmpty()) {
            tickerBar.visibility = View.VISIBLE
            startTickerAnimation(tText, tSpeed)
        } else {
            tickerBar.visibility = View.GONE
            lastTickerConfig = ""
            stopTickerAnimation()
        }

        val qrOn = SignagePrefs.isQrEnabled(this)
        val payload = QrGenerator.buildPayload(SignagePrefs.getQrType(this), SignagePrefs.getQrValue(this))
        if (qrOn && payload.isNotEmpty()) {
            if (payload != lastQrPayload) {
                val bmp = QrGenerator.generateBitmap(payload, 240)
                if (bmp != null) {
                    clientQrImage.setImageBitmap(bmp)
                    lastQrPayload = payload
                }
            }
            applyQrLayout()
            clientQrCard.visibility = View.VISIBLE
        } else {
            clientQrCard.visibility = View.GONE
        }
    }

    private fun applyMuteState() {
        val vol = if (SignagePrefs.isMuted(this)) 0f else 1f
        try { mediaPlayerRef?.setVolume(vol, vol) } catch (_: Exception) {}
    }

    private fun updateClock() {
        clockTime.text = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
    }

    private fun showImageWithTransition(bmp: Bitmap) {
        val style = SignagePrefs.getTransition(this)
        val dur = SignagePrefs.getTransitionMs(this).toLong()
        val w = resources.displayMetrics.widthPixels.toFloat().coerceAtLeast(1280f)

        val incoming = if (useImageA) imageViewA else imageViewB
        val outgoing = if (useImageA) imageViewB else imageViewA
        useImageA = !useImageA

        incoming.animate().cancel()
        outgoing.animate().cancel()

        incoming.setImageBitmap(bmp)
        incoming.bringToFront()
        emptyContainer.bringToFront()
        clockTime.bringToFront()
        bottomContainer.bringToFront()
        clientQrCard.bringToFront()
        if (ipBannerOverlay.visibility == View.VISIBLE) ipBannerOverlay.bringToFront()
        if (splashOverlay.visibility == View.VISIBLE) splashOverlay.bringToFront()

        incoming.visibility = View.VISIBLE
        incoming.scaleX = 1f
        incoming.scaleY = 1f
        incoming.translationX = 0f

        when (style) {
            "slide" -> {
                incoming.alpha = 1f
                incoming.translationX = w
                incoming.animate().translationX(0f).setDuration(dur).start()
                if (outgoing.visibility == View.VISIBLE) {
                    outgoing.animate().translationX(-w * 0.35f).alpha(0f).setDuration(dur)
                        .withEndAction {
                            outgoing.visibility = View.GONE
                            outgoing.translationX = 0f
                            outgoing.alpha = 0f
                        }.start()
                }
            }
            "zoom" -> {
                incoming.alpha = 0f
                incoming.scaleX = 1.08f
                incoming.scaleY = 1.08f
                incoming.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(dur).start()
                if (outgoing.visibility == View.VISIBLE) {
                    outgoing.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(dur)
                        .withEndAction {
                            outgoing.visibility = View.GONE
                            outgoing.scaleX = 1f
                            outgoing.scaleY = 1f
                            outgoing.alpha = 0f
                        }.start()
                }
            }
            else -> { // crossfade (default)
                incoming.alpha = 0f
                incoming.animate().alpha(1f).setDuration(dur).start()
                if (outgoing.visibility == View.VISIBLE) {
                    outgoing.animate().alpha(0f).setDuration(dur)
                        .withEndAction {
                            outgoing.visibility = View.GONE
                            outgoing.alpha = 0f
                        }.start()
                }
            }
        }

        if (videoView.visibility == View.VISIBLE) {
            handler.postDelayed({
                videoView.stopPlayback()
                videoView.visibility = View.GONE
            }, dur)
        }
    }

    private fun fadeOutImagesForVideo() {
        val dur = SignagePrefs.getTransitionMs(this).toLong().coerceAtMost(700L)
        listOf(imageViewA, imageViewB).forEach { iv ->
            if (iv.visibility == View.VISIBLE) {
                iv.animate().alpha(0f).setDuration(dur)
                    .withEndAction {
                        iv.visibility = View.GONE
                        iv.alpha = 0f
                    }
                    .start()
            }
        }
    }

    private fun updateEmptyIpBanner() {
        val ip = uploadServer.getLocalIpAddress()
        val prefix = "ব্রাউজারে সার্চ করুন: "
        val addr = if (ip != "TV-IP" && ip.isNotEmpty()) "$ip:8080" else "Wi-Fi কানেক্ট করুন"
        val full = prefix + addr
        val span = SpannableString(full)
        span.setSpan(ForegroundColorSpan(Color.parseColor("#1E3A8A")), 0, prefix.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        liveIpText.text = span
    }

    private fun playCurrent() {
        handler.removeCallbacks(nextSlideRunnable)
        if (playlist.isEmpty()) {
            videoView.stopPlayback()
            videoView.visibility = View.GONE
            imageViewA.visibility = View.GONE
            imageViewB.visibility = View.GONE
            updateEmptyIpBanner()
            emptyContainer.visibility = View.VISIBLE
            emptyContainer.bringToFront()
            if (splashOverlay.visibility == View.VISIBLE) splashOverlay.bringToFront()
            return
        }

        emptyContainer.visibility = View.GONE
        if (currentIndex !in playlist.indices) currentIndex = 0
        val file = playlist[currentIndex]

        if (!file.exists()) {
            playlist = SignagePrefs.getCombinedPlaylist(this)
            if (playlist.isEmpty()) { playCurrent(); return }
            currentIndex %= playlist.size
            playCurrent()
            return
        }

        if (file.extension.equals("mp4", true)) {
            videoView.visibility = View.VISIBLE
            videoView.setOnPreparedListener { mp ->
                mediaPlayerRef = mp
                mp.isLooping = playlist.size == 1
                applyMuteState()
                mp.setOnInfoListener { _, what, _ ->
                    if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                        fadeOutImagesForVideo()
                    }
                    false
                }
                if (!isPausedState) videoView.start()
                handler.postDelayed({ fadeOutImagesForVideo() }, 350L)
            }
            videoView.setOnCompletionListener {
                if (!isPausedState) playNext()
            }
            videoView.setOnErrorListener { _, _, _ ->
                handler.postDelayed({ playNext() }, 1000)
                true
            }
            videoView.setVideoURI(Uri.fromFile(file))
        } else {
            val bmp = decodeScaledBitmap(file)
            if (bmp == null) {
                handler.postDelayed({ playNext() }, 800)
                return
            }
            showImageWithTransition(bmp)
            if (!isPausedState) {
                handler.postDelayed(nextSlideRunnable, SignagePrefs.getImageSeconds(this) * 1000L)
            }
        }
    }

    private fun decodeScaledBitmap(file: File): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val reqW = resources.displayMetrics.widthPixels.coerceAtLeast(1280)
            val reqH = resources.displayMetrics.heightPixels.coerceAtLeast(720)
            var sample = 1
            while (bounds.outWidth / sample > reqW * 2 || bounds.outHeight / sample > reqH * 2) sample *= 2
            BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: Throwable) { null }
    }

    private fun playNext() {
        if (playlist.isEmpty()) { playCurrent(); return }
        currentIndex = (currentIndex + 1) % playlist.size
        playCurrent()
    }

    private fun playPrev() {
        if (playlist.isEmpty()) { playCurrent(); return }
        currentIndex = (currentIndex - 1 + playlist.size) % playlist.size
        playCurrent()
    }

    private fun enterImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                )
        }
    }
}
