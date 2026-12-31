package com.cleantv.signage

object KioskGuard {
    @Volatile
    var kioskActive: Boolean = false

    @Volatile
    var allowSettingsUntilMs: Long = 0L

    fun allowSettingsFor(durationMs: Long = 120_000L) {
        allowSettingsUntilMs = System.currentTimeMillis() + durationMs
    }

    fun isSettingsAllowed(): Boolean = System.currentTimeMillis() < allowSettingsUntilMs
}
