package com.cleantv.signage

import android.content.Context
import java.io.File

object SignagePrefs {
    private const val PREFS_NAME = "hld_prefs"
    const val DEFAULT_PIN = "2005"

    private const val KEY_MUTED = "muted"
    private const val KEY_IMAGE_SECONDS = "image_seconds"
    private const val KEY_TRANSITION = "transition_style"
    private const val KEY_TRANSITION_MS = "transition_ms"
    private const val KEY_TICKER_ENABLED = "ticker_enabled"
    private const val KEY_TICKER_TEXT = "ticker_text"
    private const val KEY_TICKER_SPEED = "ticker_speed"
    private const val KEY_CLOCK_ENABLED = "clock_enabled"
    private const val KEY_QR_ENABLED = "qr_enabled"
    private const val KEY_SHOP_NAME = "shop_name"
    private const val KEY_QR_TYPE = "qr_type"
    private const val KEY_QR_VALUE = "qr_value"
    private const val KEY_QR_CAPTION = "qr_caption"
    private const val KEY_QR_POS = "qr_pos"
    private const val KEY_QR_SIZE = "qr_size"
    private const val KEY_QR_SIZE_DP = "qr_size_dp"
    private const val KEY_CLOCK_SIZE_SP = "clock_size_sp"
    private const val KEY_QR_SHOW_TEXT = "qr_show_text"

    fun adsDir(context: Context): File {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun orderFile(context: Context): File = File(adsDir(context), "playlist_order.txt")
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isMuted(context: Context): Boolean = prefs(context).getBoolean(KEY_MUTED, false)
    fun setMuted(context: Context, value: Boolean) = prefs(context).edit().putBoolean(KEY_MUTED, value).apply()

    fun getImageSeconds(context: Context): Int = prefs(context).getInt(KEY_IMAGE_SECONDS, 8).coerceIn(2, 120)
    fun setImageSeconds(context: Context, seconds: Int) = prefs(context).edit().putInt(KEY_IMAGE_SECONDS, seconds.coerceIn(2, 120)).apply()

    fun getTransition(context: Context): String = prefs(context).getString(KEY_TRANSITION, "crossfade").orEmpty()
    fun setTransition(context: Context, style: String) = prefs(context).edit().putString(KEY_TRANSITION, style).apply()

    fun getTransitionMs(context: Context): Int = prefs(context).getInt(KEY_TRANSITION_MS, 800).coerceIn(300, 2000)
    fun setTransitionMs(context: Context, ms: Int) = prefs(context).edit().putInt(KEY_TRANSITION_MS, ms.coerceIn(300, 2000)).apply()

    fun isTickerEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_TICKER_ENABLED, false)
    fun setTickerEnabled(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(KEY_TICKER_ENABLED, enabled).apply()

    fun getTickerText(context: Context): String =
        prefs(context).getString(KEY_TICKER_TEXT, "স্বাগতম! আপনার ডিজিটাল যাত্রার বিশ্বস্ত সঙ্গী — Happy Life · 01333512963").orEmpty()
    fun setTickerText(context: Context, text: String) = prefs(context).edit().putString(KEY_TICKER_TEXT, text).apply()

    fun getTickerSpeed(context: Context): String = prefs(context).getString(KEY_TICKER_SPEED, "medium").orEmpty()
    fun setTickerSpeed(context: Context, speed: String) = prefs(context).edit().putString(KEY_TICKER_SPEED, speed).apply()

    fun isClockEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_CLOCK_ENABLED, true)
    fun setClockEnabled(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(KEY_CLOCK_ENABLED, enabled).apply()

    fun isQrEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_QR_ENABLED, false)
    fun setQrEnabled(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(KEY_QR_ENABLED, enabled).apply()

    fun getShopName(context: Context): String = prefs(context).getString(KEY_SHOP_NAME, "").orEmpty()
    fun setShopName(context: Context, name: String) = prefs(context).edit().putString(KEY_SHOP_NAME, name).apply()

    fun getQrType(context: Context): String = prefs(context).getString(KEY_QR_TYPE, "whatsapp").orEmpty()
    fun setQrType(context: Context, type: String) = prefs(context).edit().putString(KEY_QR_TYPE, type).apply()

    fun getQrValue(context: Context): String = prefs(context).getString(KEY_QR_VALUE, "").orEmpty()
    fun setQrValue(context: Context, value: String) = prefs(context).edit().putString(KEY_QR_VALUE, value).apply()

    fun getQrCaption(context: Context): String = prefs(context).getString(KEY_QR_CAPTION, "স্ক্যান করুন").orEmpty()
    fun setQrCaption(context: Context, caption: String) = prefs(context).edit().putString(KEY_QR_CAPTION, caption).apply()

    fun getQrPos(context: Context): String = prefs(context).getString(KEY_QR_POS, "bottom-left").orEmpty()
    fun setQrPos(context: Context, pos: String) = prefs(context).edit().putString(KEY_QR_POS, pos).apply()

    fun getQrSize(context: Context): String = prefs(context).getString(KEY_QR_SIZE, "small").orEmpty()
    fun setQrSize(context: Context, size: String) = prefs(context).edit().putString(KEY_QR_SIZE, size).apply()

    fun getQrSizeDp(context: Context): Int {
        val saved = prefs(context).getInt(KEY_QR_SIZE_DP, -1)
        if (saved in 36..120) return saved
        return if (getQrSize(context) == "medium") 64 else 48
    }
    fun setQrSizeDp(context: Context, dp: Int) = prefs(context).edit().putInt(KEY_QR_SIZE_DP, dp.coerceIn(36, 120)).apply()

    fun getClockSizeSp(context: Context): Int = prefs(context).getInt(KEY_CLOCK_SIZE_SP, 20).coerceIn(12, 42)
    fun setClockSizeSp(context: Context, sp: Int) = prefs(context).edit().putInt(KEY_CLOCK_SIZE_SP, sp.coerceIn(12, 42)).apply()

    fun isQrShowText(context: Context): Boolean = prefs(context).getBoolean(KEY_QR_SHOW_TEXT, true)
    fun setQrShowText(context: Context, show: Boolean) = prefs(context).edit().putBoolean(KEY_QR_SHOW_TEXT, show).apply()

    fun isMediaFile(file: File): Boolean {
        if (!file.isFile) return false
        val ext = file.extension.lowercase()
        return ext == "mp4" || ext == "jpg" || ext == "jpeg" || ext == "png"
    }

    fun isImageFile(file: File): Boolean {
        val ext = file.extension.lowercase()
        return ext == "jpg" || ext == "jpeg" || ext == "png"
    }

    fun isVideoFile(file: File): Boolean = file.extension.lowercase() == "mp4"

    fun getUsbMediaFiles(): List<File> {
        val found = mutableListOf<File>()
        val candidates = listOf(File("/storage"), File("/mnt/usb"), File("/mnt/media_rw"))
        for (root in candidates) {
            if (!root.exists() || !root.isDirectory) continue
            val directAds = File(root, "ads")
            if (directAds.exists() && directAds.isDirectory) {
                directAds.listFiles { f -> isMediaFile(f) }?.sortedBy { it.name.lowercase() }?.let { found.addAll(it) }
            }
            val children = root.listFiles() ?: continue
            for (child in children) {
                val n = child.name.lowercase()
                if (!child.isDirectory || n == "emulated" || n == "self" || n == "ads") continue
                val adsDir = File(child, "ads")
                if (adsDir.exists() && adsDir.isDirectory && adsDir.canRead()) {
                    adsDir.listFiles { f -> isMediaFile(f) }?.sortedBy { it.name.lowercase() }?.let { found.addAll(it) }
                }
            }
        }
        return found.distinctBy { it.absolutePath }
    }

    fun getOrderedInternalMediaFiles(context: Context): List<File> {
        val dir = adsDir(context)
        val existing = dir.listFiles { f -> isMediaFile(f) }?.associateBy { it.name }.orEmpty()
        val ordered = mutableListOf<File>()
        val seen = mutableSetOf<String>()
        val of = orderFile(context)
        if (of.exists()) {
            of.readLines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { name ->
                val f = existing[name]
                if (f != null && seen.add(name)) ordered.add(f)
            }
        }
        existing.keys.sortedBy { it.lowercase() }.forEach { name ->
            if (seen.add(name)) ordered.add(existing[name]!!)
        }
        saveOrder(context, ordered.map { it.name })
        return ordered
    }

    fun getCombinedPlaylist(context: Context): List<File> =
        getOrderedInternalMediaFiles(context) + getUsbMediaFiles()

    fun saveOrder(context: Context, names: List<String>) {
        try { orderFile(context).writeText(names.joinToString("\n")) } catch (_: Exception) {}
    }

    fun moveItem(context: Context, name: String, delta: Int) {
        val names = getOrderedInternalMediaFiles(context).map { it.name }.toMutableList()
        val idx = names.indexOf(name)
        val target = idx + delta
        if (idx >= 0 && target in names.indices) {
            val item = names.removeAt(idx)
            names.add(target, item)
            saveOrder(context, names)
        }
    }
}
