package app.knotwork.android.presentation.ui.settings

import android.content.Context
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.v2.createComposeRule
import app.knotwork.design.components.dialogs.typedConfirmMatches
import app.knotwork.design.screens.settings.MemorySettingsViewState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The clear-memory dialog tells the user the word its gate takes. The word is a
 * resource in the interface language, and the hint once named the English word
 * whatever the language — so a Russian dialog asked for "yes" and accepted only
 * the Russian word.
 *
 * The memory screen names a model that cannot tell facts from questions, and only while
 * extraction is on: with it off there is nothing the model keeps from working.
 */
@RunWith(RobolectricTestRunner::class)
class SettingsViewStateBuildersTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun clearMemoryDialog() = checkNotNull(
        destructiveActionFor(
            SettingsUiState(pendingDestructive = PendingDestructiveAction.ClearMemory),
            context,
            PendingDestructiveAction.ClearMemory,
        ),
    )

    @Test
    fun `given an unfit model when the memory screen is built then it is named only while extraction is on`() {
        val built = mutableMapOf<String, MemorySettingsViewState>()
        composeTestRule.setContent {
            mapOf(
                "on" to SettingsUiState(memoryUnfitModelName = "small", autoExtractEnabled = true),
                "off" to SettingsUiState(memoryUnfitModelName = "small", autoExtractEnabled = false),
                "fit" to SettingsUiState(autoExtractEnabled = true),
            ).forEach { (case, state) -> built[case] = buildMemoryViewState(state, LocalContext.current) }
        }
        composeTestRule.waitForIdle()

        val banner = checkNotNull(built.getValue("on").unfitModelBanner)
        assertTrue(banner, banner.startsWith("small can't tell facts about you"))
        assertEquals("Choose a model", built.getValue("on").chooseModelLabel)
        assertNull(built.getValue("off").unfitModelBanner)
        assertNull(built.getValue("fit").unfitModelBanner)
    }

    @Test
    fun `given the app in English when the clear-memory dialog is built then its hint reads as before`() {
        val dialog = clearMemoryDialog()

        assertEquals("Type yes to confirm", dialog.hint)
        assertEquals("yes", dialog.keyword)
    }

    @Test
    @Config(qualifiers = "ru")
    fun `given the app in Russian when the clear-memory dialog is built then the hint names the word the gate takes`() {
        val dialog = clearMemoryDialog()

        assertTrue("hint must name ${dialog.keyword}: ${dialog.hint}", dialog.hint.contains(dialog.keyword))
        assertTrue(typedConfirmMatches(input = dialog.keyword, keyword = dialog.keyword))
        assertEquals("да", dialog.keyword)
    }
}
