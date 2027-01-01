package app.knotwork.design.screens.settings

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.knotwork.design.theme.KnotworkTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The memory screen's warning that the active model cannot tell facts from questions: its
 * button opens the model list, and without a warning there is neither.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xhdpi")
class MemoryUnfitModelBannerTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `given the warning when its button is tapped then the model list opens`() {
        var opened = 0
        composeTestRule.setContent {
            KnotworkTheme {
                MemorySettingsContent(
                    state = SettingsPreview.memoryUnfitModel(),
                    callbacks = SettingsCallbacks(onManageModelsClick = { opened++ }),
                )
            }
        }

        composeTestRule.onNodeWithTag(MEMORY_UNFIT_MODEL_BANNER_TAG).assertIsDisplayed()
        composeTestRule.onNodeWithText("Choose a model").performClick()

        composeTestRule.runOnIdle { assertEquals(1, opened) }
    }

    @Test
    fun `given nothing known against the model when shown then there is no warning`() {
        composeTestRule.setContent {
            KnotworkTheme { MemorySettingsContent(state = SettingsPreview.memory()) }
        }

        composeTestRule.onNodeWithTag(MEMORY_UNFIT_MODEL_BANNER_TAG).assertDoesNotExist()
    }
}
