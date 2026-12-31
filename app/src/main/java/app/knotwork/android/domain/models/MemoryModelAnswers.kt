package app.knotwork.android.domain.models

/**
 * How a local model has answered the control messages
 * [app.knotwork.android.domain.services.MemoryModelCheck] asks it, so far. Kept after every
 * answer, so a check that was interrupted goes on from the first message not asked yet.
 *
 * @property subject What was asked, and of which file. The answers hold for exactly that.
 * @property right Whether each answer was right, in the order the messages are asked. Fewer
 *   than there are messages while the check is not finished, or when the first ones
 *   already settled it.
 */
data class MemoryModelAnswers(val subject: Subject, val right: List<Boolean>) {

    /**
     * The file and the messages the answers are about. Another file under the same path, or
     * other messages in a later release, make another subject, so old answers never count
     * for it.
     *
     * @property modelPath Absolute path of the model file.
     * @property fileSizeBytes The file's length.
     * @property fileModifiedAtMs The file's last-modified time, in epoch milliseconds.
     * @property questionsHash Hash of the prompts the model is sent and of the number of
     *   wrong answers it is allowed.
     */
    data class Subject(
        val modelPath: String,
        val fileSizeBytes: Long,
        val fileModifiedAtMs: Long,
        val questionsHash: Int,
    )
}
