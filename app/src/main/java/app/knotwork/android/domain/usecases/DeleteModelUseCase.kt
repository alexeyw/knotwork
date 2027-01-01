package app.knotwork.android.domain.usecases

import app.knotwork.android.domain.engine.LlmInferenceEngine
import app.knotwork.android.domain.repositories.LocalModelRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Deletes an installed model with everything kept for it: the file, the record and the
 * performance history, what the runtime cached for the file, and the loaded engine if it runs
 * this model.
 *
 * The user is not kept waiting for a running answer: the engine is released once the answer
 * ends (see [LlmInferenceEngine.onModelFileChanged]). Until then the file's space is not free.
 *
 * @property localModelRepository Deletes the file, the record and the performance history.
 * @property llmInferenceEngine Drops what it holds of the deleted file.
 */
class DeleteModelUseCase @Inject constructor(
    private val localModelRepository: LocalModelRepository,
    private val llmInferenceEngine: LlmInferenceEngine,
) {

    /**
     * Deletes the model with the given [modelId]; does nothing when there is none.
     *
     * Runs to its end even when the caller is cancelled: a user who leaves the screen while a
     * multi-gigabyte file is being deleted would otherwise keep its cache and its loaded engine.
     *
     * @param modelId The ID of the model in the registry.
     */
    suspend operator fun invoke(modelId: Long) {
        withContext(NonCancellable) {
            localModelRepository.deleteModelById(modelId)?.let { path ->
                llmInferenceEngine.onModelFileChanged(path)
            }
        }
    }
}
