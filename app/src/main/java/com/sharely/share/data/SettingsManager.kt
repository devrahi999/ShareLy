package com.sharely.share.data

import android.content.Context
import androidx.annotation.MainThread
import androidx.appcompat.app.AppCompatDelegate
import java.security.SecureRandom
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Preferences are updated by UI actions; the server reads immutable settings snapshots. */
class SettingsManager(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val random = SecureRandom()

    private val _settings: MutableStateFlow<ShareSettings>
    val settings: StateFlow<ShareSettings>

    init {
        migrateLegacyPreferencesIfNeeded(context)
        val storedPin = prefs.getString(KEY_SECURITY_PIN, null)?.takeIf(::validPin) ?: generatePin().also {
            prefs.edit().putString(KEY_SECURITY_PIN, it).apply()
        }
        val initialThemeMode = ThemeChoice.fromNightMode(
            prefs.getInt(KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_YES),
        ).nightMode
        val initialPort = prefs.getInt(KEY_SERVER_PORT, DEFAULT_PORT).takeIf(::validPort) ?: DEFAULT_PORT
        val initialPinEnabled = prefs.getBoolean(KEY_PIN_ENABLED, false)
        val initialKeepAwake = prefs.getBoolean(KEY_KEEP_SCREEN_AWAKE, true)

        _settings = MutableStateFlow(
            ShareSettings(
                pinEnabled = initialPinEnabled,
                securityPin = storedPin,
                serverPort = initialPort,
                keepScreenAwake = initialKeepAwake,
                themeMode = initialThemeMode,
                onboardingCompleted = prefs.getBoolean(KEY_ONBOARDING_COMPLETED, false),
                autoSaveIncoming = prefs.getBoolean(KEY_AUTO_SAVE_INCOMING, true),
            ),
        )
        settings = _settings.asStateFlow()
    }

    val serverPort: Int get() = _settings.value.serverPort
    val themeMode: Int get() = _settings.value.themeMode
    val onboardingCompleted: Boolean get() = _settings.value.onboardingCompleted

    @MainThread
    fun completeOnboarding() {
        val current = _settings.value
        if (!current.onboardingCompleted) save(current.copy(onboardingCompleted = true))
    }

    @MainThread
    fun setAutoSaveIncoming(enabled: Boolean) {
        val current = _settings.value
        if (current.autoSaveIncoming != enabled) save(current.copy(autoSaveIncoming = enabled))
    }

    @MainThread
    fun setPinEnabled(enabled: Boolean) {
        val current = _settings.value
        if (current.pinEnabled == enabled) return
        save(current.copy(pinEnabled = enabled, pinRevision = current.pinRevision + 1))
    }

    @MainThread
    fun regeneratePin() {
        val current = _settings.value
        var next: String
        do {
            next = generatePin()
        } while (next == current.securityPin)
        save(current.copy(securityPin = next, pinRevision = current.pinRevision + 1))
    }

    @MainThread
    fun setServerPort(port: Int) {
        require(validPort(port)) { "Port out of range: $port" }
        val current = _settings.value
        if (current.serverPort == port) return
        save(current.copy(serverPort = port))
    }

    @MainThread
    fun setKeepScreenAwake(enabled: Boolean) {
        val current = _settings.value
        if (current.keepScreenAwake == enabled) return
        save(current.copy(keepScreenAwake = enabled))
    }

    @MainThread
    fun setTheme(choice: ThemeChoice) {
        val mode = choice.nightMode
        val current = _settings.value
        if (current.themeMode != mode) {
            save(current.copy(themeMode = mode))
        }
        AppCompatDelegate.setDefaultNightMode(mode)
    }

    @MainThread
    fun markNotificationPromptShown(): Boolean {
        if (prefs.getBoolean(KEY_NOTIFICATION_PROMPT_SHOWN, false)) return false
        prefs.edit().putBoolean(KEY_NOTIFICATION_PROMPT_SHOWN, true).apply()
        return true
    }

    private fun generatePin(): String = random.nextInt(10_000).toString().padStart(4, '0')

    private fun save(next: ShareSettings) {
        _settings.value = next
        prefs.edit()
            .putBoolean(KEY_PIN_ENABLED, next.pinEnabled)
            .putString(KEY_SECURITY_PIN, next.securityPin)
            .putInt(KEY_SERVER_PORT, next.serverPort)
            .putBoolean(KEY_KEEP_SCREEN_AWAKE, next.keepScreenAwake)
            .putInt(KEY_THEME_MODE, next.themeMode)
            .putBoolean(KEY_ONBOARDING_COMPLETED, next.onboardingCompleted)
            .putBoolean(KEY_AUTO_SAVE_INCOMING, next.autoSaveIncoming)
            .apply()
    }

    private fun migrateLegacyPreferencesIfNeeded(context: Context) {
        if (prefs.getBoolean(KEY_MIGRATED, false)) return
        val legacy = context.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit().putBoolean(KEY_MIGRATED, true)
        if (legacy.contains("night_mode") && !prefs.contains(KEY_THEME_MODE)) {
            editor.putInt(KEY_THEME_MODE, legacy.getInt("night_mode", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM))
        }
        if (legacy.contains("port") && !prefs.contains(KEY_SERVER_PORT)) {
            legacy.getInt("port", DEFAULT_PORT).takeIf(::validPort)?.let { editor.putInt(KEY_SERVER_PORT, it) }
        }
        if (legacy.contains("pin")) {
            val oldPin = legacy.getString("pin", null)?.takeIf(::validPin)
            if (oldPin != null) {
                if (!prefs.contains(KEY_PIN_ENABLED)) editor.putBoolean(KEY_PIN_ENABLED, true)
                if (!prefs.contains(KEY_SECURITY_PIN)) editor.putString(KEY_SECURITY_PIN, oldPin)
            }
        }
        if (legacy.contains("keep_awake") && !prefs.contains(KEY_KEEP_SCREEN_AWAKE)) {
            editor.putBoolean(KEY_KEEP_SCREEN_AWAKE, legacy.getBoolean("keep_awake", true))
        }
        if (legacy.getBoolean("notification_prompt_shown", false)) {
            editor.putBoolean(KEY_NOTIFICATION_PROMPT_SHOWN, true)
        }
        editor.apply()
    }

    companion object {
        const val DEFAULT_PORT = 8080
        const val FALLBACK_PORT_START = 8081
        const val FALLBACK_PORT_END = 8090
        private const val PREFS_NAME = "sharely_settings"
        private const val LEGACY_PREFS_NAME = "appearance"
        private const val KEY_MIGRATED = "migrated_v4"
        private const val KEY_PIN_ENABLED = "pin_enabled"
        private const val KEY_SECURITY_PIN = "security_pin"
        private const val KEY_SERVER_PORT = "server_port"
        private const val KEY_KEEP_SCREEN_AWAKE = "keep_screen_awake"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_NOTIFICATION_PROMPT_SHOWN = "notification_prompt_shown"
        private const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
        private const val KEY_AUTO_SAVE_INCOMING = "auto_save_incoming"

        fun validPort(port: Int): Boolean = port in 1024..65535
        fun validPin(pin: String): Boolean = pin.length == 4 && pin.all { it in '0'..'9' }
    }
}
