package app.knotwork.design.components.controls

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import app.knotwork.design.theme.KnotworkTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Behaviour of [KnotworkCompactSlider]: the caller owns the value, the slider only
 * reports what the finger asks for. The snapshots draw the slider at rest and see none
 * of this.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h760dp-xhdpi")
class KnotworkCompactSliderTest {

    @get:Rule
    val rule = createComposeRule()

    /** Every value the slider reported, in order. */
    private val reported = mutableListOf<Float>()

    /** How many times the slider said the gesture was over. */
    private var finished = 0

    @Test
    fun `given a caller that stores the value when dragged then the slider follows the finger`() {
        rule.setContent {
            var value by remember { mutableFloatStateOf(0f) }
            Subject(value = value, onValueChange = { value = it })
        }

        dragToTheEnd()

        assertEquals(1f, shown().current, 0f)
        assertTrue("reported on the way, not once at the end: $reported", reported.size > 1)
        assertEquals("the gesture ends once", 1, finished)
    }

    @Test
    fun `given a caller that keeps its value when dragged then the slider stays on it`() {
        rule.setContent { Subject(value = 0.25f, onValueChange = {}) }

        dragToTheEnd()

        assertTrue("the drag was reported", reported.isNotEmpty())
        assertEquals(0.25f, shown().current, 0f)
    }

    @Test
    fun `given a new value from the caller when no finger touches it then the slider shows it`() {
        var value by mutableFloatStateOf(0f)
        rule.setContent { Subject(value = value, onValueChange = {}) }

        rule.runOnIdle { value = 0.75f }

        assertEquals(0.75f, shown().current, 0f)
        assertTrue("a value set by the caller is not reported back: $reported", reported.isEmpty())
    }

    @Test
    fun `given steps when dragged then only the steps are reported`() {
        rule.setContent {
            var value by remember { mutableFloatStateOf(0f) }
            Subject(value = value, onValueChange = { value = it }, range = 0f..4f, steps = 3)
        }

        dragToTheEnd()

        assertEquals(emptyList<Float>(), reported.filterNot { it in listOf(0f, 1f, 2f, 3f, 4f) })
        assertEquals(4f, shown().current, 0f)
    }

    @Test
    fun `given another range from the caller when shown then the value is read on it`() {
        var range by mutableStateOf(0f..1f)
        rule.setContent { Subject(value = 1f, onValueChange = {}, range = range) }

        rule.runOnIdle { range = 0f..10f }

        assertEquals(0f..10f, shown().range)
        assertEquals(1f, shown().current, 0f)
    }

    /** The slider under test, 200 dp wide, recording what it reports. */
    @Composable
    private fun Subject(
        value: Float,
        onValueChange: (Float) -> Unit,
        range: ClosedFloatingPointRange<Float> = 0f..1f,
        steps: Int = 0,
    ) {
        KnotworkTheme {
            KnotworkCompactSlider(
                value = value,
                onValueChange = {
                    reported += it
                    onValueChange(it)
                },
                valueRange = range,
                steps = steps,
                onValueChangeFinished = { finished++ },
                modifier = Modifier.width(200.dp).testTag(TAG),
            )
        }
    }

    /**
     * Drags from a tenth of the width past the right end, in several moves. Not from the very
     * edge: there a slider standing at its minimum reports nothing, Material's own included.
     */
    private fun dragToTheEnd() {
        rule.onNodeWithTag(TAG).performTouchInput {
            down(percentOffset(START, 0.5f))
            repeat(DRAG_MOVES) { moveBy(Offset(width / (DRAG_MOVES - 1f), 0f)) }
            up()
        }
        rule.waitForIdle()
    }

    /** What the slider tells accessibility it stands at. */
    private fun shown(): ProgressBarRangeInfo =
        rule.onNodeWithTag(TAG).fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]

    private companion object {
        const val TAG = "slider"
        const val DRAG_MOVES = 8
        const val START = 0.1f
    }
}
