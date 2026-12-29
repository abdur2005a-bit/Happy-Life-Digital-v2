package com.cleantv.signage

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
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
    private lateinit var emptyMessage: TextView
    private lateinit var splashOverlay: LinearLayout
    private lateinit var clockTime: TextView
    private lateinit var tickerBar: LinearLayout
    private lateinit var tickerText: TextView
    private lateinit var clientQrCard: LinearLayout
    private lateinit var clientQrImage: ImageView
    private lateinit var clientShopName: TextView
    private lateinit var clientQrCaption: TextView

    private lateinit var uploadServer: LocalUploadServer
    private lateinit var audioManager: AudioManager
    private var mediaPlayerRef: MediaPlayer? = null
    private var playlist: List<File> = emptyList()
    private var currentIndex = 0
    private var splashDone = false
    private var isPausedState = false
    private var lastQrPayload = ""
    private var useImageA = true

    private val handler = Handler(Looper.getMainLooper())
    private var centerTapCount = 0
    private val resetTapRunnable = Runnable { centerTapCount = 0 }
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
        emptyMessage = findViewById(R.id.emptyMessage)
        splashOverlay = findViewById(R.id.splashOverlay)
        clockTime = findViewById(R.id.clockTime)
        tickerBar = findViewById(R.id.tickerBar)
        tickerText = findViewById(R.id.tickerText)
        clientQrCard = findViewById(R.id.clientQrCard)
        clientQrImage = findViewById(R.id.clientQrImage)
        clientShopName = findViewById(R.id.clientShopName)
        clientQrCaption = findViewById(R.id.clientQrCaption)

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
        }
    }

    override fun getNowPlayingName(): String {
        if (playlist.isEmpty() || currentIndex !in playlist.indices) return "কিছুই চলছে না"
        val f = playlist[currentIndex]
        val src = if (f.absolutePath.startsWith(SignagePrefs.adsDir(this).absolutePath)) "" else " [USB]"
        return f.name + src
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
        enterImmersiveMode()
        handler.post(clockRunnable)
        handler.post(usbScanRunnable)
        applyUiSettings()
        if (splashDone && !isPausedState && playlist.isNotEmpty() && videoView.visibility == View.VISIBLE && !videoView.isPlaying) {
            playCurrent()
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(clockRunnable)
        handler.removeCallbacks(usbScanRunnable)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersiveMode()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        uploadServer.stop()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Blocked in kiosk mode
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            centerTapCount++
            handler.removeCallbacks(resetTapRunnable)
            handler.postDelayed(resetTapRunnable, 2000)
            if (centerTapCount >= 5) {
                centerTapCount = 0
                showExitPinDialog()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun showExitPinDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "Enter PIN"
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Happy Life Digital — Exit")
            .setMessage("কিওস্ক মোড থেকে বের হতে PIN দিন:")
            .setView(input)
            .setPositiveButton("Exit") { _, _ ->
                if (input.text.toString().trim() == SignagePrefs.DEFAULT_PIN) {
                    try { stopLockTask() } catch (_: Exception) {}
                    finish()
                } else {
                    Toast.makeText(this, "ভুল PIN!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyUiSettings() {
        clockTime.visibility = if (SignagePrefs.isClockEnabled(this)) View.VISIBLE else View.GONE

        val tickerOn = SignagePrefs.isTickerEnabled(this)
        val tText = SignagePrefs.getTickerText(this).trim()
        if (tickerOn && tText.isNotEmpty()) {
            tickerBar.visibility = View.VISIBLE
            tickerText.text = "$tText      •      $tText"
            tickerText.isSelected = true
        } else {
            tickerBar.visibility = View.GONE
        }

        val qrOn = SignagePrefs.isQrEnabled(this)
        val payload = QrGenerator.buildPayload(SignagePrefs.getQrType(this), SignagePrefs.getQrValue(this))
        if (qrOn && payload.isNotEmpty()) {
            if (payload != lastQrPayload) {
                val bmp = QrGenerator.generateBitmap(payload, 220)
                if (bmp != null) {
                    clientQrImage.setImageBitmap(bmp)
                    lastQrPayload = payload
                }
            }
            val shop = SignagePrefs.getShopName(this).trim()
            val cap = SignagePrefs.getQrCaption(this).trim()
            clientShopName.text = shop
            clientShopName.visibility = if (shop.isNotEmpty()) View.VISIBLE else View.GONE
            clientQrCaption.text = if (cap.isNotEmpty()) cap else "স্ক্যান করুন"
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
        val incoming = if (useImageA) imageViewA else imageViewB
        val outgoing = if (useImageA) imageViewB else imageViewA
        useImageA = !useImageA

        val style = SignagePrefs.getTransition(this)
        val duration = SignagePrefs.getTransitionMs(this).toLong()

        incoming.animate().cancel()
        outgoing.animate().cancel()
        incoming.setImageBitmap(bmp)
        incoming.bringToFront()
        // Keep overlays above image layers
        clockTime.bringToFront()
        findViewById<View>(R.id.bottomContainer).bringToFront()
        splashOverlay.bringToFront()

        incoming.visibility = View.VISIBLE
        incoming.translationX = 0f
        incoming.scaleX = 1f
        incoming.scaleY = 1f

        when (style) {
            "slide" -> {
                val w = (incoming.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels).toFloat()
                incoming.alpha = 1f
                incoming.translationX = w
                incoming.animate()
                    .translationX(0f)
                    .setDuration(duration)
                    .withEndAction {
                        outgoing.visibility = View.GONE
                        outgoing.translationX = 0f
                    }
                    .start()
            }
            "fadezoom" -> {
                incoming.alpha = 0f
                incoming.scaleX = 1.08f
                incoming.scaleY = 1.08f
                incoming.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(duration)
                    .withEndAction {
                        outgoing.visibility = View.GONE
                        outgoing.alpha = 0f
                    }
                    .start()
            }
            else -> {
                // Smooth Crossfade (dissolve)
                incoming.alpha = 0f
                incoming.animate()
                    .alpha(1f)
                    .setDuration(duration)
                    .withEndAction {
                        outgoing.visibility = View.GONE
                        outgoing.alpha = 0f
                    }
                    .start()
            }
        }
    }

    private fun fadeOutImagesForVideo() {
        val duration = SignagePrefs.getTransitionMs(this).toLong()
        listOf(imageViewA, imageViewB).forEach { iv ->
            if (iv.visibility == View.VISIBLE) {
                iv.animate()
                    .alpha(0f)
                    .setDuration(duration)
                    .withEndAction {
                        iv.visibility = View.GONE
                        iv.alpha = 0f
                    }
                    .start()
            }
        }
    }

    private fun playCurrent() {
        handler.removeCallbacks(nextSlideRunnable)
        if (playlist.isEmpty()) {
            videoView.stopPlayback()
            videoView.visibility = View.GONE
            imageViewA.visibility = View.GONE
            imageViewB.visibility = View.GONE
            emptyMessage.visibility = View.VISIBLE
            emptyMessage.text = "ফোনের ব্রাউজার থেকে ভিডিও বা ছবি আপলোড করুন:\n\nhttp://${uploadServer.getLocalIpAddress()}:8080\n\nPIN: ${SignagePrefs.DEFAULT_PIN}\n\nঅথবা USB পেনড্রাইভে ads/ ফোল্ডারে রাখুন।"
            return
        }

        emptyMessage.visibility = View.GONE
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
                        // First video frame is ready: smoothly dissolve away previous image!
                        fadeOutImagesForVideo()
                    }
                    false
                }
                if (!isPausedState) videoView.start()
                // Fallback fade out in case firmware doesn't emit INFO_VIDEO_RENDERING_START
                handler.postDelayed({ fadeOutImagesForVideo() }, 450L)
            }
            videoView.setOnCompletionListener {
                if (playlist.size > 1 && !isPausedState) playNext()
            }
            videoView.setOnErrorListener { _, _, _ ->
                handler.postDelayed({ playNext() }, 3000)
                true
            }
            videoView.setVideoURI(Uri.fromFile(file))
        } else {
            val bmp = decodeScaledBitmap(file)
            if (bmp != null) {
                showImageWithTransition(bmp)
                // Stop video softly after image covers it
                handler.postDelayed({
                    if (playlist.isNotEmpty() && !playlist[currentIndex].extension.equals("mp4", true)) {
                        videoView.stopPlayback()
                        mediaPlayerRef = null
                        videoView.visibility = View.GONE
                    }
                }, SignagePrefs.getTransitionMs(this).toLong() + 100L)
                if (!isPausedState) {
                    handler.postDelayed(nextSlideRunnable, SignagePrefs.getImageSeconds(this) * 1000L)
                }
            } else {
                handler.postDelayed(nextSlideRunnable, 2000)
            }
        }
    }

    private fun decodeScaledBitmap(file: File): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val reqW = resources.displayMetrics.widthPixels.coerceAtLeast(1280)
        val reqH = resources.displayMetrics.heightPixels.coerceAtLeast(720)
        var sample = 1
        while (bounds.outWidth / sample > reqW * 2 || bounds.outHeight / sample > reqH * 2) sample *= 2
        BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (_: Exception) { null }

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
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
        }
    }
}
