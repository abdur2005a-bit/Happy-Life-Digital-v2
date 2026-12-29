package com.cleantv.signage

import android.app.Activity
import android.app.AlertDialog
import android.graphics.BitmapFactory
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

class MainActivity : Activity() {

    private lateinit var videoView: VideoView
    private lateinit var imageView: ImageView
    private lateinit var emptyMessage: TextView
    private lateinit var splashOverlay: LinearLayout
    private lateinit var clockOverlay: LinearLayout
    private lateinit var clockTime: TextView
    private lateinit var clockDate: TextView
    private lateinit var tickerBar: LinearLayout
    private lateinit var tickerText: TextView

    private lateinit var uploadServer: LocalUploadServer
    private var mediaPlayerRef: MediaPlayer? = null
    private var playlist: List<File> = emptyList()
    private var currentIndex = 0
    private var splashDone = false

    private val handler = Handler(Looper.getMainLooper())
    private var centerTapCount = 0
    private val resetTapRunnable = Runnable { centerTapCount = 0 }
    private val nextSlideRunnable = Runnable { playNext() }
    private val clockRunnable = object : Runnable {
        override fun run() {
            updateClock()
            handler.postDelayed(this, 15_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        videoView = findViewById(R.id.videoView)
        imageView = findViewById(R.id.imageView)
        emptyMessage = findViewById(R.id.emptyMessage)
        splashOverlay = findViewById(R.id.splashOverlay)
        clockOverlay = findViewById(R.id.clockOverlay)
        clockTime = findViewById(R.id.clockTime)
        clockDate = findViewById(R.id.clockDate)
        tickerBar = findViewById(R.id.tickerBar)
        tickerText = findViewById(R.id.tickerText)

        enterImmersiveMode()
        try { startLockTask() } catch (_: Exception) {}

        uploadServer = LocalUploadServer(this, port = 8080) {
            applyUiSettings()
            applyMuteState()
            val updated = SignagePrefs.getOrderedMediaFiles(this)
            val changed = updated.map { it.name } != playlist.map { it.name }
            playlist = updated
            if (splashDone && (changed || playlist.isEmpty())) {
                currentIndex = 0
                playCurrent()
            }
        }
        uploadServer.start()

        playlist = SignagePrefs.getOrderedMediaFiles(this)
        applyUiSettings()
        updateClock()

        // 3-Second Branded Splash Screen
        splashOverlay.visibility = View.VISIBLE
        handler.postDelayed({
            splashDone = true
            splashOverlay.visibility = View.GONE
            playCurrent()
        }, 3000)
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveMode()
        handler.post(clockRunnable)
        applyUiSettings()
        if (splashDone && playlist.isNotEmpty() && videoView.visibility == View.VISIBLE && !videoView.isPlaying) {
            playCurrent()
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(clockRunnable)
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
        // Blocked to keep kiosk mode active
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
        clockOverlay.visibility = if (SignagePrefs.isClockEnabled(this)) View.VISIBLE else View.GONE

        val tickerOn = SignagePrefs.isTickerEnabled(this)
        val tText = SignagePrefs.getTickerText(this).trim()
        if (tickerOn && tText.isNotEmpty()) {
            tickerBar.visibility = View.VISIBLE
            tickerText.text = "$tText      •      $tText"
            tickerText.isSelected = true
        } else {
            tickerBar.visibility = View.GONE
        }
    }

    private fun applyMuteState() {
        val vol = if (SignagePrefs.isMuted(this)) 0f else 1f
        try { mediaPlayerRef?.setVolume(vol, vol) } catch (_: Exception) {}
    }

    private fun updateClock() {
        val now = Date()
        clockTime.text = SimpleDateFormat("h:mm a", Locale.getDefault()).format(now)
        clockDate.text = SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(now)
    }

    private fun playCurrent() {
        handler.removeCallbacks(nextSlideRunnable)
        if (playlist.isEmpty()) {
            videoView.stopPlayback()
            videoView.visibility = View.GONE
            imageView.visibility = View.GONE
            emptyMessage.visibility = View.VISIBLE
            emptyMessage.text = "ফোনের ব্রাউজার থেকে ভিডিও বা ছবি আপলোড করুন:

http://${uploadServer.getLocalIpAddress()}:8080

PIN: ${SignagePrefs.DEFAULT_PIN}"
            return
        }

        emptyMessage.visibility = View.GONE
        if (currentIndex !in playlist.indices) currentIndex = 0
        val file = playlist[currentIndex]

        if (file.extension.equals("mp4", true)) {
            imageView.visibility = View.GONE
            videoView.visibility = View.VISIBLE
            videoView.setOnPreparedListener { mp ->
                mediaPlayerRef = mp
                mp.isLooping = playlist.size == 1
                applyMuteState()
                videoView.start()
            }
            videoView.setOnCompletionListener {
                if (playlist.size > 1) playNext()
            }
            videoView.setOnErrorListener { _, _, _ ->
                handler.postDelayed({ playNext() }, 3000)
                true
            }
            videoView.setVideoURI(Uri.fromFile(file))
        } else {
            videoView.stopPlayback()
            mediaPlayerRef = null
            videoView.visibility = View.GONE
            imageView.visibility = View.VISIBLE
            val bmp = BitmapFactory.decodeFile(file.absolutePath)
            if (bmp != null) {
                imageView.setImageBitmap(bmp)
                val delayMs = SignagePrefs.getImageSeconds(this) * 1000L
                handler.postDelayed(nextSlideRunnable, delayMs)
            } else {
                handler.postDelayed(nextSlideRunnable, 2000)
            }
        }
    }

    private fun playNext() {
        if (playlist.isEmpty()) {
            playCurrent()
            return
        }
        currentIndex = (currentIndex + 1) % playlist.size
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
