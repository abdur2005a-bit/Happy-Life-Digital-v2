package com.cleantv.signage

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

class SignageApp : Application() {

    override fun onCreate() {
        super.onCreate()
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                if (KioskGuard.kioskActive && shouldRestartAfterCrash()) {
                    scheduleRestart()
                }
            } catch (_: Exception) {}
            defaultHandler?.uncaughtException(thread, throwable)
            android.os.Process.killProcess(android.os.Process.myPid())
            System.exit(1)
        }
    }

    private fun shouldRestartAfterCrash(): Boolean {
        val prefs = getSharedPreferences("hld_recovery", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val raw = prefs.getString("crash_times", "").orEmpty()
        val recent = raw.split(",")
            .mapNotNull { it.toLongOrNull() }
            .filter { now - it < 60_000L }
            .toMutableList()
        if (recent.size >= 3) return false
        recent.add(now)
        prefs.edit().putString("crash_times", recent.joinToString(",")).commit()
        return true
    }

    private fun scheduleRestart() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val flags = PendingIntent.FLAG_ONE_SHOT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val pi = PendingIntent.getActivity(this, 9001, intent, flags)
        val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        am.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 3000L, pi)
    }
}
