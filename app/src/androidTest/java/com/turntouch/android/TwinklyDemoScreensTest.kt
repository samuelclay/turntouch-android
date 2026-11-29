package com.turntouch.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Walks the Twinkly screens in the offline demo, which shows sample lights and sends nothing. */
class TwinklyDemoScreensTest {
    @get:Rule val rule=createAndroidComposeRule<MainActivity>()

    private fun capture(name: String) {
        rule.waitForIdle(); Thread.sleep(500)
        InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { bitmap ->
            File(rule.activity.getExternalFilesDir(null),"twinkly-$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
            bitmap.recycle()
        }
    }

    private fun press(direction: String) {
        rule.onNodeWithContentDescription("$direction button").performScrollTo().performTouchInput { click() }
        rule.mainClock.advanceTimeBy(500)
    }

    @Test fun demoShowsTwinklyLightsAndButtonOptions() {
        val real=(rule.activity.application as TurnTouchApp).state
        val secrets=real.context.getSharedPreferences("connections",0).all.toMap()
        if(Localization.needsWelcome)rule.onNodeWithText("Continue").performClick()
        var wasOnboarding=false
        rule.runOnIdle { wasOnboarding=real.onboarding; real.onboarding=false; real.screen="demo" }
        try {
            rule.onNodeWithText("Offline demo").assertIsDisplayed()
            rule.onNodeWithText("Edit buttons").performClick()
            rule.onNodeWithText("Change").performClick()
            rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Twinkly"))
            rule.onNodeWithText("Twinkly").performClick()
            rule.onNodeWithText("String lights and effects").assertIsDisplayed()

            // Sleep pairs its single and double tap durations; the sample lights are both listed.
            press("South")
            rule.onNodeWithContentDescription("Single tap: sleep duration").performScrollTo().assertIsDisplayed()
            rule.onNodeWithContentDescription("Double tap: sleep duration").assertExists()
            rule.onNodeWithText("30 seconds").assertExists()
            rule.onNodeWithText("2 seconds").assertExists()
            rule.onNodeWithText("Sample window").performScrollTo().assertIsDisplayed()
            rule.onNodeWithText("Sample tree + Sample window").assertExists()
            capture("sleep-options")

            // An effect button defaults to the first and second effects.
            press("South")
            press("North")
            rule.onNodeWithContentDescription("Change action 1").performScrollTo().performClick()
            rule.onNodeWithText("Trigger effect").performScrollTo().performClick()
            rule.waitUntil(5000) { rule.onAllNodesWithText("Relax").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithContentDescription("Double tap selector").performScrollTo()
            rule.onNodeWithText("Sunset").assertExists()
            capture("effect-options")
            rule.onNodeWithContentDescription("Single tap selector").performClick()
            rule.onNodeWithText("Built-in effect 5").performScrollTo()
            capture("effect-picker")
            rule.onNodeWithText("Playlist").performScrollTo().performClick()
            rule.onNodeWithContentDescription("North button").assertExists()

            // The lights list shows each sample light's status.
            press("North")
            rule.onNodeWithText("Twinkly options").performScrollTo().performClick()
            rule.onNodeWithText("Sample tree").assertIsDisplayed()
            rule.onNodeWithText("On · Relax · 70%").assertIsDisplayed()
            rule.onNodeWithText("Off").assertIsDisplayed()
            rule.onNodeWithText("Search for new lights").assertIsDisplayed()
            // The sample lights are synced as a Twinkly group, listed before the lights.
            rule.onNodeWithText("Sample tree + Sample window").assertIsDisplayed()
            rule.onNodeWithText("Lights: 2 · Partly on").assertIsDisplayed()
            rule.onNodeWithText("Rename").assertIsDisplayed()
            capture("lights")
            rule.onNodeWithText("New group...").performScrollTo().performClick()
            rule.onNodeWithText("Name the group and choose its lights.").assertIsDisplayed()
            rule.onNode(hasSetTextAction()).performTextInput("Porch")
            rule.onAllNodesWithText("Sample tree").filterToOne(hasAnyAncestor(isDialog())).performClick()
            capture("group-editor")
            rule.onNodeWithText("Save").performClick()
            rule.onNodeWithText("Porch").assertIsDisplayed()
            rule.onNodeWithText("Lights: 1 · On").assertIsDisplayed()
            capture("lights-groups")
            rule.onNodeWithContentDescription("Delete Porch").performClick()
            rule.onNodeWithText("Porch").assertDoesNotExist()
            rule.onNodeWithContentDescription("Forget Sample window").performClick()
            rule.onNodeWithText("Sample window").assertDoesNotExist()
            capture("lights-forgot")
            rule.onNodeWithText("Search for new lights").performClick()
            rule.waitUntil(5000) { rule.onAllNodesWithText("Sample window").fetchSemanticsNodes().isNotEmpty() }
            rule.onAllNodesWithText("Done").onFirst().performClick()
            rule.onNodeWithText("Exit demo").performClick()
            rule.runOnIdle { assertEquals(secrets,real.context.getSharedPreferences("connections",0).all) }
        } finally { rule.runOnIdle { real.screen="remote"; real.onboarding=wasOnboarding } }
    }
}
