package com.cleantv.signage

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

class KioskAccessibilityService : AccessibilityService() {

    private var lastRelaunchMs = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (!KioskGuard.kioskActive || KioskGuard.isSettingsAllowed()) return

        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isEmpty() || pkg == packageName) return
        if (pkg == "com.android.systemui" || pkg == "android") return

        // Anti-loop cooldown (1.5 seconds) so weak TV boxes never stutter or freeze
        val now = System.currentTimeMillis()
        if (now - lastRelaunchMs < 1500L) return
        lastRelaunchMs = now

        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK
                        or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        or Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            startActivity(intent)
        } catch (_: Exception) {}
    }

    override fun onInterrupt() {
        // Nothing to clean up
    }
}
