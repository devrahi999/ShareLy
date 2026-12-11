package com.sharely.share.ui.main

import android.content.Intent
import com.sharely.share.ui.main.MainActivity.Companion.ACTION_SETUP_COMPLETED
import com.sharely.share.ui.main.ShareShortcutsHelper.LauncherDestination
import org.junit.Assert.assertEquals
import org.junit.Test

class SetupHomeRouteTest {
    @Test
    fun firstCompletionWithRevealExtraEntersHomeWithReveal() {
        assertEquals(SetupHomeRoute.REVEAL_HOME, SetupHomeRoute.resolve(ACTION_SETUP_COMPLETED, setupComplete = true) { true })
    }

    @Test
    fun interruptedSetupOrMissingRevealExtraCannotStartReveal() {
        assertEquals(SetupHomeRoute.SETUP_RETURN, SetupHomeRoute.resolve(ACTION_SETUP_COMPLETED, setupComplete = false) {
            error("Do not read the reveal extra before setup is complete")
        })
        assertEquals(SetupHomeRoute.SETUP_RETURN, SetupHomeRoute.resolve(ACTION_SETUP_COMPLETED, setupComplete = true) { false })
    }

    @Test
    fun restoringHomeDoesNotReplayTheSetupReveal() {
        assertEquals(SetupHomeRoute.SETUP_RETURN, SetupHomeRoute.resolve(ACTION_SETUP_COMPLETED, setupComplete = true, restored = true) {
            error("Do not read the reveal extra when restoring the dashboard")
        })
    }

    @Test
    fun ordinaryLaunchesWidgetDestinationsAndShareIntentsAreNotSetupReturns() {
        val originalActions = listOf(null, Intent.ACTION_MAIN, Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE, MainActivity.ACTION_SHOW_LOCAL) +
            LauncherDestination.entries.map { it.action }
        for (action in originalActions) {
            assertEquals(action, SetupHomeRoute.ORIGINAL_LAUNCH, SetupHomeRoute.resolve(action, setupComplete = true) {
                error("Only the setup completion action can request the reveal")
            })
        }
    }
}
