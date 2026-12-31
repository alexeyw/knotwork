package app.knotwork.android.domain.models

/**
 * Whether a local model can tell a message that says something about the user from an
 * ordinary question, as
 * [app.knotwork.android.domain.services.MemoryModelCheck] found by asking it.
 *
 * @property subject What was asked, and of which file. The verdict holds for exactly that.
 * @property tellsFactsApart `false` for a model that takes ordinary questions for facts
 *   about the user, or does not notice such facts: memory extraction does not run on it.
 */
data class MemoryModelVerdict(val subject: Subject, val tellsFactsApart: Boolean) {

    /**
     * The file and the questions a verdict was reached with. Another file under the same
     * path, or other questions in a later release, make another subject, so an old verdict
     * never answers for it.
     *
     * @property modelPath Absolute path of the model file.
     * @property fileSizeBytes The file's length.
     * @property fileModifiedAtMs The file's last-modified time, in epoch milliseconds.
     * @property questionsHash Hash of the prompts the model was sent and of the number of
     *   wrong answers it was allowed.
     */
    data class Subject(
        val modelPath: String,
        val fileSizeBytes: Long,
        val fileModifiedAtMs: Long,
        val questionsHash: Int,
    )
}
