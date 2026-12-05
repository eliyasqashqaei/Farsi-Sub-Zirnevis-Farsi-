package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExampleRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun appNameMatchesFarsiSub() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("FarsiSub", context.getString(R.string.app_name))
    }

    @Test
    fun deviceCapabilitiesArePopulated() {
        val app = ApplicationProvider.getApplicationContext<FarsiSubApp>()
        val caps = app.modelManager.getDeviceCapabilities()
        assertTrue(caps.apiLevel > 0)
        assertTrue(caps.freeStorageMb >= 0)
    }

    @Test
    fun mainActivityDisplaysModeCardsAndStartButton() {
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("mode_internal_card"))
        composeRule.onNodeWithTag("mode_internal_card").assertIsDisplayed()
        composeRule.onNodeWithTag("mode_mic_card").assertIsDisplayed()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("primary_toggle_button"))
        composeRule.onNodeWithTag("primary_toggle_button").assertIsDisplayed()
    }
}
