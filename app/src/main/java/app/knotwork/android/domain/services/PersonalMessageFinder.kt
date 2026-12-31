package app.knotwork.android.domain.services

import app.knotwork.android.domain.models.ChatMessage
import timber.log.Timber
import javax.inject.Inject

/**
 * Decides whether a chat holds anything for memory extraction to read: a message of the
 * user's that says something about the user and that no pass has read yet.
 *
 * It joins the three things that decision rests on: which messages are unread
 * ([MemoryExtractionProgress]), whether the active model can answer the question at all
 * ([MemoryModelCheck]), and its answer about each message ([PersonalStatementCheck]).
 *
 * @property extractionProgress Knows which of the user's messages no pass has read.
 * @property memoryModelCheck Knows whether the active model can tell facts from questions.
 * @property personalStatementCheck Asks the model about one message.
 */
class PersonalMessageFinder @Inject constructor(
    private val extractionProgress: MemoryExtractionProgress,
    private val memoryModelCheck: MemoryModelCheck,
    private val personalStatementCheck: PersonalStatementCheck,
) {

    /**
     * The messages of a chat no pass has read yet.
     *
     * @param sessionId Chat the messages belong to.
     * @param userMessages The user's messages of that chat, oldest first.
     * @return The unread ones, in the order given.
     */
    fun unread(sessionId: String, userMessages: List<ChatMessage>): List<ChatMessage> =
        extractionProgress.unread(sessionId, userMessages)

    /**
     * Asks the active model, already loaded, about the [unread] messages one by one, up to
     * the first that says something about the user. A message found to say nothing is marked
     * read at once; one the model failed on stays unread.
     *
     * A model that cannot tell facts from questions, or that the check reached no verdict on,
     * is not asked. The messages stay unread, so a model chosen later is asked about them.
     *
     * @param sessionId Chat the messages belong to.
     * @param unread The user's messages no pass has read, oldest first.
     * @return `true` when one of them says something about the user.
     */
    suspend fun anyIsPersonal(sessionId: String, unread: List<ChatMessage>): Boolean {
        if (memoryModelCheck.tellsFactsApart() != true) {
            Timber.tag(TAG).d("The active model is not known to tell facts from questions; not asking it")
            return false
        }
        return unread.any { message ->
            val answer = personalStatementCheck.saysSomethingPersonal(message.content)
            if (answer == false) extractionProgress.markRead(sessionId, listOf(message))
            answer == true
        }
    }

    /**
     * Records that a pass has read [messages] to the end.
     *
     * @param sessionId Chat the messages belong to.
     * @param messages The messages it read.
     */
    fun markRead(sessionId: String, messages: List<ChatMessage>) = extractionProgress.markRead(sessionId, messages)

    private companion object {
        const val TAG = "PersonalMessageFinder"
    }
}
