package me.haroldmartin.einktodos

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LaunchTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun launchesToAppTitle() {
        assertEquals("me.haroldmartin.einktodos", composeTestRule.activity.packageName)
        composeTestRule.onNodeWithText("E-ink Todos").assertIsDisplayed()
    }
}
