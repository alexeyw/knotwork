package app.knotwork.android.domain.services

import app.knotwork.android.domain.models.ChatMessage
import app.knotwork.android.domain.models.Role
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [PersonalMessageFinder]: which answers make a message read, where the
 * asking stops, and that a model not known to tell facts from questions is never asked.
 */
class PersonalMessageFinderTest {

    private val modelCheck = mockk<MemoryModelCheck> { coEvery { tellsFactsApart() } returns true }
    private val statementCheck = mockk<PersonalStatementCheck>()
    private val finder = PersonalMessageFinder(MemoryExtractionProgress(), modelCheck, statementCheck)

    private val chat = listOf("question", "failed", "fact", "later").mapIndexed { index, text ->
        ChatMessage(
            id = index + 1L,
            sessionId = CHAT,
            role = Role.USER,
            content = text,
            timestamp = System.currentTimeMillis() + index,
        )
    }

    init {
        coEvery { statementCheck.saysSomethingPersonal(any()) } returns true
        coEvery { statementCheck.saysSomethingPersonal("question") } returns false
        coEvery { statementCheck.saysSomethingPersonal("failed") } returns null
    }

    private fun unread(): List<String> = finder.unread(CHAT, chat).map { it.content }

    @Test
    fun `given a fact among the messages when asked then asking stops at it and only a plain no is read`() = runTest {
        assertTrue(finder.anyIsPersonal(CHAT, chat))

        coVerify(exactly = 0) { statementCheck.saysSomethingPersonal("later") }
        assertEquals(listOf("failed", "fact", "later"), unread())
    }

    @Test
    fun `given no fact when asked then the answer is no and a message without an answer stays unread`() = runTest {
        assertFalse(finder.anyIsPersonal(CHAT, chat.take(2)))

        assertEquals(listOf("failed", "fact", "later"), unread())
    }

    @Test
    fun `given a model that cannot tell or has no verdict when asked then no message is put to it`() = runTest {
        listOf(false, null).forEach { verdict ->
            coEvery { modelCheck.tellsFactsApart() } returns verdict

            assertFalse(finder.anyIsPersonal(CHAT, chat))
        }

        coVerify(exactly = 0) { statementCheck.saysSomethingPersonal(any()) }
        assertEquals(chat.map { it.content }, unread())
    }

    @Test
    fun `given a pass that ended when its messages are marked then none is unread`() {
        finder.markRead(CHAT, chat)

        assertEquals(emptyList<String>(), unread())
    }

    private companion object {
        const val CHAT = "chat"
    }
}
