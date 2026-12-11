package com.sharely.share.data

import androidx.appcompat.app.AppCompatDelegate

enum class ThemeChoice(val nightMode: Int) {
    SYSTEM(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
    LIGHT(AppCompatDelegate.MODE_NIGHT_NO),
    DARK(AppCompatDelegate.MODE_NIGHT_YES);

    companion object {
        fun fromNightMode(mode: Int): ThemeChoice =
            entries.firstOrNull { it.nightMode == mode } ?: SYSTEM
    }
}

data class ShareSettings(
    val pinEnabled: Boolean,
    val securityPin: String,
    val serverPort: Int,
    val keepScreenAwake: Boolean,
    val themeMode: Int,
    val pinRevision: Long = 0,
    val onboardingCompleted: Boolean = false,
    val autoSaveIncoming: Boolean = true,
    val autoSortIncoming: Boolean = false,
    val duplicateShield: Boolean = true,
) {
    val theme: ThemeChoice get() = ThemeChoice.fromNightMode(themeMode)
    val activePin: String? get() = if (pinEnabled) securityPin else null
    internal val incomingSaveOptions get() = IncomingSaveOptions(autoSortIncoming, duplicateShield)
}
