package app.knotwork.android.domain.services

import app.knotwork.android.domain.models.ChatMessage
import app.knotwork.android.domain.models.Role
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [MemoryExtractionProgress]: which of a chat's messages are unread
 * before the first pass, after one, and after a restart of the process.
 */
class MemoryExtractionProgressTest {

    private val progress = MemoryExtractionProgress()

    /** A message written while the process runs. */
    private fun fresh(id: Long?) = ChatMessage(
        id = id,
        sessionId = CHAT,
        role = Role.USER,
        content = "message $id",
        timestamp = System.currentTimeMillis(),
    )

    /** A message written before the process started. */
    private fun old(id: Long) = fresh(id).copy(timestamp = 1L)

    private fun unreadIds(vararg messages: ChatMessage, sessionId: String = CHAT) =
        progress.unread(sessionId, messages.toList()).map { it.id }

    @Test
    fun `given a new chat when several replies shared one pass then every message is unread, in order`() {
        assertEquals(listOf(1L, 2L, 3L), unreadIds(fresh(1), fresh(2), fresh(3)))
    }

    @Test
    fun `given messages a pass has read when the chat goes on then only the later ones are unread`() {
        // Given
        progress.markRead(CHAT, listOf(fresh(1), fresh(2)))

        // When / Then
        assertEquals(listOf(3L, 4L), unreadIds(fresh(1), fresh(2), fresh(3), fresh(4)))
    }

    @Test
    fun `given a message between two read ones when asked then it is still unread`() {
        // Given — the model failed on the second message, not on the third.
        progress.markRead(CHAT, listOf(fresh(1)))
        progress.markRead(CHAT, listOf(fresh(3)))

        // When / Then
        assertEquals(listOf(2L), unreadIds(fresh(1), fresh(2), fresh(3)))
    }

    @Test
    fun `given a chat from before the process started when asked then only its last message is unread`() {
        assertEquals(listOf(3L), unreadIds(old(1), old(2), old(3)))
        assertEquals(listOf(4L, 5L), unreadIds(old(1), old(2), old(3), fresh(4), fresh(5)))
    }

    @Test
    fun `given the last old message was read when asked again then nothing is unread`() {
        // Given
        progress.markRead(CHAT, listOf(old(3)))

        // When / Then
        assertEquals(emptyList<Long>(), unreadIds(old(1), old(2), old(3)))
    }

    @Test
    fun `given one chat was read when another is asked then its messages are unread`() {
        // Given
        progress.markRead(CHAT, listOf(fresh(1)))

        // When / Then
        assertEquals(listOf(1L), unreadIds(fresh(1), sessionId = "another chat"))
    }

    @Test
    fun `given a message without an id when marked then no other one counts as read`() {
        // Given
        progress.markRead(CHAT, listOf(fresh(null)))

        // When / Then
        assertEquals(listOf(null, 1L), unreadIds(fresh(null), fresh(1)))
    }

    @Test
    fun `given no messages when asked then nothing is unread`() {
        assertEquals(emptyList<Long>(), unreadIds())
    }

    private companion object {
        const val CHAT = "chat"
    }
}
