package app.knotwork.android.presentation.ui.memory

import app.knotwork.android.R
import app.knotwork.android.presentation.ui.common.PickedDocumentSave
import app.knotwork.android.presentation.ui.common.UiText
import app.knotwork.android.presentation.ui.common.messageOr

/**
 * What the user is told when a memory export left no file: the same words on the Memory
 * screen and in Settings, which offer the same action.
 *
 * @return The name of the file the user has to delete, when one was left; else the reason
 *   the platform gave, such as a full disk; else that the export did not happen.
 */
fun PickedDocumentSave.Failed.memoryExportText(): UiText {
    val reason = cause?.message?.takeIf { it.isNotBlank() }
    return messageOr(
        if (reason == null) {
            UiText(R.string.memory_msg_export_error)
        } else {
            UiText.of(R.string.settings_memory_export_failed, reason)
        },
    )
}
