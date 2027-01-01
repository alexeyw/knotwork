package app.knotwork.android.presentation.ui.memory

import app.knotwork.android.R
import app.knotwork.android.di.IoDispatcher
import app.knotwork.android.domain.usecases.ExportMemoryBaseUseCase
import app.knotwork.android.presentation.state.TransientMessageRelay
import app.knotwork.android.presentation.ui.common.PickedDocument
import app.knotwork.android.presentation.ui.common.PickedDocumentSave
import app.knotwork.android.presentation.ui.common.UiText
import app.knotwork.android.presentation.ui.common.messageOr
import app.knotwork.android.presentation.ui.common.save
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Saves the whole memory base into a document the user picked: the one path behind
 * *Export* on the Memory screen and in Settings.
 *
 * A large memory takes a while to write, and the user may have left the screen by the time
 * it fails. So a failure goes to the app-wide [TransientMessageRelay], whose host outlives
 * every screen, and a started export ends whether or not its caller is still there.
 *
 * @property exportMemoryBase Serialises the memory base to a stream.
 * @property messageRelay Tells the user about a failure.
 * @property ioDispatcher Carries the provider calls and the writing.
 */
class MemoryExporter @Inject constructor(
    private val exportMemoryBase: ExportMemoryBaseUseCase,
    private val messageRelay: TransientMessageRelay,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    /**
     * Writes every memory into [picked]. A failure has been told to the user by the time
     * this returns.
     *
     * @param picked The document the picker created.
     * @return How many memories the document holds, or `null` when the export failed.
     */
    suspend fun exportTo(picked: PickedDocument): Int? = withContext(NonCancellable) {
        when (val outcome = picked.save(ioDispatcher) { exportMemoryBase(it) }) {
            is PickedDocumentSave.Saved -> outcome.value
            is PickedDocumentSave.Failed -> {
                messageRelay.post(failureText(outcome))
                null
            }
        }
    }

    /** The name of a file left behind; else the platform's reason, such as a full disk; else a plain failure. */
    private fun failureText(failed: PickedDocumentSave.Failed): UiText {
        val reason = failed.cause?.message?.takeIf { it.isNotBlank() }
        return failed.messageOr(
            if (reason == null) {
                UiText(R.string.memory_msg_export_error)
            } else {
                UiText.of(R.string.settings_memory_export_failed, reason)
            },
        )
    }
}
