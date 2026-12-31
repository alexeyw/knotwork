package app.knotwork.android.domain.services

import app.knotwork.android.domain.models.ChatMessage
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Remembers which of a chat's user messages memory extraction has already read, so
 * that [PersonalStatementCheck] is asked about each one once.
 *
 * A pass runs after a reply, but not after every reply: replies that follow each
 * other quickly share one pass, and a pass is cancelled when the next reply
 * finishes first. So "the last message" is not enough, and a message counts as
 * read only when the pass that read it says so ([markRead]).
 *
 * Kept in memory, for as long as the process lives. Of the messages written before
 * the process started only the chat's last one is unread: asking about a whole old
 * chat again would take one model call a message. So a message is lost to extraction
 * when the process ends before its pass and the user goes on in that chat later.
 */
@Singleton
class MemoryExtractionProgress @Inject constructor() {

    private val startedAt: Long = System.currentTimeMillis()
    private val readIds = ConcurrentHashMap<String, Set<Long>>()

    /**
     * The messages of a chat no pass has read yet.
     *
     * @param sessionId Chat the messages belong to.
     * @param userMessages The user's messages of that chat, oldest first.
     * @return Those not marked read that were written since the process started, and
     *   the last one whenever it was written; in the order given.
     */
    fun unread(sessionId: String, userMessages: List<ChatMessage>): List<ChatMessage> {
        val read = readIds[sessionId].orEmpty()
        return userMessages.filterIndexed { index, message ->
            message.id !in read && (message.timestamp >= startedAt || index == userMessages.lastIndex)
        }
    }

    /**
     * Records that a pass has read [messages] to the end.
     *
     * @param sessionId Chat the messages belong to.
     * @param messages The messages it read. One without an id was never stored and
     *   is not recorded.
     */
    fun markRead(sessionId: String, messages: List<ChatMessage>) {
        readIds.merge(sessionId, messages.mapNotNull { it.id }.toSet()) { before, now -> before + now }
    }
}
