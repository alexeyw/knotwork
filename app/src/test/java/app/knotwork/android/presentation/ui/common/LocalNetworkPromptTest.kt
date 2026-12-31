package app.knotwork.android.presentation.ui.common

import app.knotwork.android.data.network.FakeLocalNetworkAccess
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [LocalNetworkPrompt]: an action waits for the user's answer, and only when it has to. */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalNetworkPromptTest {

    private val url = "http://192.168.1.20/mcp"

    @Test
    fun `given an address that needs no permission when asked then the action goes on without a question`() = runTest {
        val prompt = LocalNetworkPrompt(FakeLocalNetworkAccess(missing = false))

        prompt.askIfNeeded(url)

        assertNull(prompt.question.value)
    }

    @Test
    fun `given a missing permission when asked then the action waits for the answer`() = runTest {
        val prompt = LocalNetworkPrompt(FakeLocalNetworkAccess(missing = true))
        var went = false
        launch {
            prompt.askIfNeeded(url)
            went = true
        }
        advanceUntilIdle()
        val before = went
        assertNotNull(prompt.question.value)

        prompt.onAnswered()
        advanceUntilIdle()

        assertFalse(before)
        assertTrue(went)
        assertNull(prompt.question.value)
    }

    @Test
    fun `given an open question when a second action asks then both wait for the one answer`() = runTest {
        val prompt = LocalNetworkPrompt(FakeLocalNetworkAccess(missing = true))
        var went = 0
        repeat(2) {
            launch {
                prompt.askIfNeeded(url)
                went++
            }
        }
        advanceUntilIdle()

        prompt.onAnswered()
        advanceUntilIdle()

        assertEquals(2, went)
    }

    @Test
    fun `given a question when the screen is built anew then it is shown once`() = runTest {
        val prompt = LocalNetworkPrompt(FakeLocalNetworkAccess(missing = true))
        val waiting = launch { prompt.askIfNeeded(url) }
        advanceUntilIdle()
        val question = checkNotNull(prompt.question.value)

        assertTrue(question.takeToShow())
        assertFalse(question.takeToShow())
        prompt.onAnswered()
        waiting.join()
    }

    @Test
    fun `given an action cancelled over an open question when another asks then the answer still reaches it`() =
        runTest {
            // The system's dialog stays open when Cancel is pressed under it; its answer belongs to whoever waits.
            val prompt = LocalNetworkPrompt(FakeLocalNetworkAccess(missing = true))
            val first = launch { prompt.askIfNeeded(url) }
            advanceUntilIdle()
            first.cancelAndJoin()
            var went = false
            launch {
                prompt.askIfNeeded(url)
                went = true
            }
            advanceUntilIdle()

            prompt.onAnswered()
            advanceUntilIdle()

            assertTrue(went)
        }
}
