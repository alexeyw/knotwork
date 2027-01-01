package app.knotwork.design.components.chat

import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.knotwork.design.components.chips.Risk
import app.knotwork.design.theme.KnotworkTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * What a screen reader is given for the arguments of a [HitlConfirmationCard]: the host's
 * text, every character of it.
 *
 * The expanded block draws each run of equally indented lines as a paragraph of its own
 * ([withHangingIndent]), and the line break between two of them used to be missing from the
 * text TalkBack reads: in arguments that are not JSON, the last word of one line ran into
 * the first word of the next. The text is read here where the system takes it, from the
 * accessibility node, not from Compose's own tree.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// Tall enough for every row: the system makes no accessibility node for a text off the screen.
@Config(sdk = [36], qualifiers = "w360dp-h3000dp-xhdpi")
class HitlConfirmationCardArgumentsSpokenTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var view: View

    @Test
    fun `given lines at different indents when expanded then the screen reader gets every line break`() {
        setCard(NOT_JSON, expand = true)

        assertEquals(NOT_JSON, spoken())
    }

    @Test
    fun `given json when expanded then the screen reader gets the host's text`() {
        setCard(JSON, expand = true)

        assertEquals(JSON, spoken())
    }

    @Test
    fun `given arguments when collapsed then the screen reader gets the host's text`() {
        setCard(NOT_JSON, expand = false)

        assertEquals(NOT_JSON, spoken())
    }

    @Test
    fun `given a value too long for one text when expanded then its pieces read as the host's text`() {
        setCard(LONG, expand = true)

        assertTrue("one text holds the whole value", argumentNodes().size > 1)
        assertEquals(LONG, spoken())
    }

    @Test
    fun `given expanded arguments when read by character then each is where it is drawn`() {
        setCard(NOT_JSON + "\n" + LONG, expand = true)

        // TalkBack finds a character or a line to read by its offset in the drawn text, so the
        // two texts may differ in what a character is, never in where it is.
        argumentNodes().forEach { node ->
            val drawn = node.drawnText()
            val said = composeTestRule.runOnIdle { node.spokenText() }
            assertEquals(drawn.length, said.length)
            said.indices.filter { said[it] != drawn[it] }.forEach {
                assertEquals("only a line break may be drawn as something else", '\n' to ' ', said[it] to drawn[it])
            }
        }
    }

    /** What the accessibility nodes of the arguments say, in order. */
    private fun spoken(): String {
        val nodes = argumentNodes()
        return composeTestRule.runOnIdle { nodes.joinToString("") { it.spokenText() } }
    }

    /** The text of this node as the system hands it to a screen reader. */
    private fun SemanticsNode.spokenText(): String =
        checkNotNull(view.accessibilityNodeProvider.createAccessibilityNodeInfo(id)).text.toString()

    /** The text this node lays out. */
    private fun SemanticsNode.drawnText(): String {
        val layouts = mutableListOf<TextLayoutResult>()
        composeTestRule.runOnIdle { config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) }
        return layouts.single().layoutInput.text.text
    }

    /** The texts of the arguments block: the children of the one node that expands or collapses it. */
    private fun argumentNodes(): List<SemanticsNode> = composeTestRule
        .onNode(
            hasClickAction() and
                (hasContentDescription("Expand arguments") or hasContentDescription("Collapse arguments")),
        )
        .fetchSemanticsNode()
        .let { block -> composeTestRule.onRoot(useUnmergedTree = true).fetchSemanticsNode().find(block.id) }
        .let { checkNotNull(it).withText() }

    private fun SemanticsNode.find(id: Int): SemanticsNode? =
        if (this.id == id) this else children.firstNotNullOfOrNull { it.find(id) }

    private fun SemanticsNode.withText(): List<SemanticsNode> =
        (if (config.getOrNull(SemanticsProperties.Text) != null) listOf(this) else emptyList()) +
            children.flatMap { it.withText() }

    private fun setCard(arguments: String, expand: Boolean) {
        composeTestRule.setContent {
            view = LocalView.current
            KnotworkTheme {
                HitlConfirmationCard(
                    model = HitlConfirmationModel(
                        risk = Risk.Sensitive,
                        toolName = "notes.create",
                        summary = "",
                        arguments = arguments,
                        timestamp = "14:02",
                    ),
                    pendingTypedConfirm = "",
                    onTypedConfirmChange = {},
                    allowOnceEnabled = true,
                    onAllowOnce = {},
                    onAllowAlways = null,
                    onReject = {},
                )
            }
        }
        if (expand) {
            composeTestRule.onNode(hasClickAction() and hasContentDescription("Expand arguments")).performClick()
        }
    }

    private companion object {
        /** Not JSON, shown as it came: indents that come and go, a blank line, a line of spaces. */
        const val NOT_JSON = "title: shopping\n  milk\n  bread\nnote\n    call first\n\n  twice\n   \nend"

        /** A call as the host lays it out. */
        const val JSON = "{\n  \"when\": {\n    \"minutes\": 30\n  }\n}"

        /** A value without spaces, longer than one text may lay out, between indented lines. */
        val LONG = "{\n  \"data\": \"" + "ab12".repeat(600) + "\",\n    \"deep\": 1\n}"
    }
}
