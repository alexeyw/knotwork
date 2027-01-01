package app.knotwork.android.domain.engine

import app.knotwork.android.domain.models.ChatMessage
import app.knotwork.android.domain.models.CloudProvider
import app.knotwork.android.domain.models.Role
import app.knotwork.android.domain.models.RunTreeContext
import app.knotwork.android.domain.repositories.ChatRepository
import app.knotwork.android.domain.services.EnglishChatSystemRows
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LengthLimitNotice]: one visible row per provider and run tree, and an answer that is never lost
 * because the row about it could not be saved.
 */
class LengthLimitNoticeTest {

    private val saved = mutableListOf<ChatMessage>()
    private val chatRepository = mockk<ChatRepository> { coEvery { saveMessage(capture(saved)) } returns Unit }
    private val notice = LengthLimitNotice(chatRepository, EnglishChatSystemRows)

    @Test
    fun `given a stopped answer when written then the chat gets a row that is shown`() = runTest {
        notice.write("s1", CloudProvider.ANTHROPIC, RunTreeContext.standalone())

        val row = saved.single()
        assertEquals("s1", row.sessionId)
        assertEquals(Role.SYSTEM, row.role)
        assertTrue("the chat leaves out rows that are not final", row.isFinal)
        assertEquals(EnglishChatSystemRows.answerReachedLengthLimit(CloudProvider.ANTHROPIC), row.content)
    }

    @Test
    fun `given a loop and a sub-pipeline asking one provider when written then the run leaves one row`() = runTest {
        val tree = RunTreeContext.standalone()

        notice.write("s1", CloudProvider.OPENAI, tree)
        notice.write("s1", CloudProvider.OPENAI, tree)
        notice.write("s1", CloudProvider.OPENAI, tree.nested("pipeline", visitIndex = 0))
        notice.write("s1", CloudProvider.GROQ, tree)

        assertEquals(
            listOf(CloudProvider.OPENAI, CloudProvider.GROQ).map(EnglishChatSystemRows::answerReachedLengthLimit),
            saved.map { it.content },
        )
    }

    @Test
    fun `given another run when written then it gets a row of its own`() = runTest {
        notice.write("s1", CloudProvider.OPENAI, RunTreeContext.standalone())
        notice.write("s1", CloudProvider.OPENAI, RunTreeContext.standalone())

        assertEquals(2, saved.size)
    }

    @Test
    fun `given a run without a chat when written then nothing is saved`() = runTest {
        notice.write("", CloudProvider.OPENAI, RunTreeContext.standalone())

        assertEquals(emptyList<ChatMessage>(), saved)
    }

    @Test
    fun `given the row cannot be saved when written then the run goes on, and a cancellation still ends it`() =
        runTest {
            coEvery { chatRepository.saveMessage(any()) } throws IllegalStateException("disk full")
            notice.write("s1", CloudProvider.OPENAI, RunTreeContext.standalone())

            coEvery { chatRepository.saveMessage(any()) } throws CancellationException("stopped")
            val cancelled = try {
                notice.write("s1", CloudProvider.OPENAI, RunTreeContext.standalone())
                false
            } catch (e: CancellationException) {
                e.message == "stopped"
            }
            assertTrue("a cancelled run must stay cancelled", cancelled)
        }
}
