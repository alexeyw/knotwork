package app.knotwork.android.domain.engine

import app.knotwork.android.domain.models.ChatMessage
import app.knotwork.android.domain.models.CloudProvider
import app.knotwork.android.domain.models.Role
import app.knotwork.android.domain.models.RunTreeContext
import app.knotwork.android.domain.repositories.ChatRepository
import app.knotwork.android.domain.services.ChatSystemRows
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import javax.inject.Inject

/**
 * Tells the chat that a cloud answer used by the run stopped at a length limit, so the person does
 * not take the beginning of an answer for the whole.
 *
 * The row is written when the answer arrives, before the run goes on, and so it stands above the
 * run's final message. Written at the end of the run instead it would be lost by every run that
 * pauses in between: a resumed run replays the node's recorded text and never learns how that
 * answer ended.
 *
 * @property chatRepository Where the row is saved.
 * @property chatSystemRows The sentence, in the interface language.
 */
class LengthLimitNotice @Inject constructor(
    private val chatRepository: ChatRepository,
    private val chatSystemRows: ChatSystemRows,
) {

    /**
     * Writes the row, once per provider and run tree.
     *
     * Best effort: an answer that arrived is not thrown away because the note about it could not
     * be saved.
     *
     * @param sessionId The chat the run belongs to; a blank one has no chat to tell.
     * @param provider The provider whose answer reached a length limit.
     * @param tree The run tree, which remembers what the chat was already told.
     */
    suspend fun write(sessionId: String, provider: CloudProvider, tree: RunTreeContext) {
        if (sessionId.isBlank() || !tree.lengthLimitNotices.claim(provider)) return
        try {
            chatRepository.saveMessage(
                ChatMessage(
                    sessionId = sessionId,
                    role = Role.SYSTEM,
                    content = chatSystemRows.answerReachedLengthLimit(provider),
                    timestamp = System.currentTimeMillis(),
                    // Shown in the chat: the display query leaves out rows that are not final.
                    isFinal = true,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Could not tell session %s that an answer reached its length limit", sessionId)
        }
    }
}
