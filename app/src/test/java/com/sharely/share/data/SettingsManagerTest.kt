package com.sharely.share.data

import android.content.SharedPreferences
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsManagerTest {
    private val preferences = MemoryPreferences().preferences
    private val legacy = MemoryPreferences().preferences
    private fun loadSettings() = SettingsManager(preferences) { legacy }

    @Test
    fun quickSetupDefaultsToIncompleteEvenAfterWelcomeIsAccepted() {
        val settings = loadSettings()
        assertFalse(settings.hasCompletedSetup)
        settings.completeOnboarding()

        val reopened = loadSettings()
        assertTrue(reopened.onboardingCompleted)
        assertFalse(reopened.hasCompletedSetup)
        assertFalse(reopened.hasFinishedFirstRun)
    }

    @Test
    fun quickSetupCompletionSurvivesReloadsAndOtherPreferenceWrites() {
        val settings = loadSettings()
        settings.completeOnboarding()
        settings.hasCompletedSetup = true
        assertTrue(settings.hasCompletedSetup)

        val reopened = loadSettings()
        assertTrue(reopened.hasCompletedSetup)
        assertTrue(reopened.hasFinishedFirstRun)
        reopened.setKeepScreenAwake(false)
        assertTrue(loadSettings().hasCompletedSetup)
    }

    @Test
    fun idleAutoOffDefaultsToFifteenMinutesIncludingAfterMigration() {
        legacy.edit().putInt("port", 8085).apply()
        val first = loadSettings()
        assertEquals(8085, first.serverPort)
        assertEquals(15, first.idleAutoOffMinutes.value)
        assertEquals(15, loadSettings().idleAutoOffMinutes.value)
    }

    @Test
    fun idleAutoOffChoicesUpdateTheFlowAndSurviveReopeningSettings() {
        val settings = loadSettings()
        for (minutes in listOf(10, 30, 0, 15, 0)) {
            settings.setIdleAutoOffMinutes(minutes)
            assertEquals(minutes, settings.idleAutoOffMinutes.value)
            assertEquals(minutes, loadSettings().idleAutoOffMinutes.value)
        }
        settings.setKeepScreenAwake(false)
        assertEquals(0, loadSettings().idleAutoOffMinutes.value)
    }

    @Test
    fun unsupportedTimeoutsAreRejectedAndInvalidStoredValuesUseTheDefault() {
        val settings = loadSettings()
        settings.setIdleAutoOffMinutes(30)
        assertThrows(IllegalArgumentException::class.java) { settings.setIdleAutoOffMinutes(-1) }
        assertEquals(30, loadSettings().idleAutoOffMinutes.value)

        preferences.edit().putInt("idle_auto_off_minutes", 20).apply()
        assertEquals(15, loadSettings().idleAutoOffMinutes.value)
    }

    /** Android's interface with a JVM backing store so the real preference read/write code runs. */
    private class MemoryPreferences {
        private val stored = mutableMapOf<String, Any?>()
        val preferences = proxy<SharedPreferences> { _, method, args ->
            when (method.name) {
                "getBoolean", "getInt", "getString" -> stored[args[0] as String] ?: args[1]
                "contains" -> args[0] in stored
                "edit" -> editor()
                else -> error("Unexpected preference operation: ${method.name}")
            }
        }

        private fun editor(): SharedPreferences.Editor {
            val pending = mutableMapOf<String, Any?>()
            return proxy<SharedPreferences.Editor> { editor, method, args ->
                when (method.name) {
                    "putBoolean", "putInt", "putString" -> editor.also { pending[args[0] as String] = args[1] }
                    "apply" -> { stored.putAll(pending); null }
                    else -> error("Unexpected edit operation: ${method.name}")
                }
            }
        }

        private inline fun <reified T> proxy(handler: InvocationHandler): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java), handler) as T
    }
}
