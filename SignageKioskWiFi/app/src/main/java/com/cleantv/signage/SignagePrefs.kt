package com.cleantv.signage

import android.content.Context
import java.io.File

object SignagePrefs {
    private const val PREFS_NAME = "hld_prefs"
    const val DEFAULT_PIN = "2005"

    private const val KEY_MUTED = "muted"
    private const val KEY_IMAGE_SECONDS = "image_seconds"
    private const val KEY_TICKER_ENABLED = "ticker_enabled"
    private const val KEY_TICKER_TEXT = "ticker_text"
    private const val KEY_CLOCK_ENABLED = "clock_enabled"

    fun adsDir(context: Context): File {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun orderFile(context: Context): File = File(adsDir(context), "playlist_order.txt")

    fun isMuted(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_MUTED, false)

    fun setMuted(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_MUTED, value).apply()
    }

    fun getImageSeconds(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt(KEY_IMAGE_SECONDS, 8).coerceIn(2, 120)

    fun setImageSeconds(context: Context, seconds: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_IMAGE_SECONDS, seconds.coerceIn(2, 120)).apply()
    }

    fun isTickerEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_TICKER_ENABLED, false)

    fun setTickerEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_TICKER_ENABLED, enabled).apply()
    }

    fun getTickerText(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TICKER_TEXT, "স্বাগতম! আপনার ডিজিটাল যাত্রার বিশ্বস্ত সঙ্গী — Happy Life · 01333512963")
            .orEmpty()

    fun setTickerText(context: Context, text: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_TICKER_TEXT, text).apply()
    }

    fun isClockEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_CLOCK_ENABLED, true)

    fun setClockEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_CLOCK_ENABLED, enabled).apply()
    }

    fun isMediaFile(file: File): Boolean {
        if (!file.isFile) return false
        val ext = file.extension.lowercase()
        return ext == "mp4" || ext == "jpg" || ext == "jpeg" || ext == "png"
    }

    fun getOrderedMediaFiles(context: Context): List<File> {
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

    fun saveOrder(context: Context, names: List<String>) {
        try {
            orderFile(context).writeText(names.joinToString("
"))
        } catch (_: Exception) {}
    }

    fun moveItem(context: Context, name: String, delta: Int) {
        val names = getOrderedMediaFiles(context).map { it.name }.toMutableList()
        val idx = names.indexOf(name)
        val target = idx + delta
        if (idx >= 0 && target in names.indices) {
            val item = names.removeAt(idx)
            names.add(target, item)
            saveOrder(context, names)
        }
    }
}
