package app.knotwork.android.domain.usecases

import app.knotwork.android.domain.repositories.MemoryRepository
import app.knotwork.android.domain.services.EmbeddingProvider
import app.knotwork.android.domain.services.EmbeddingProviderResolver
import timber.log.Timber
import javax.inject.Inject

/**
 * Flags the memory chunks whose vectors come from the on-device model the app shipped up to
 * 0.15.0, so that the background pass ([RecomputePendingEmbeddingsUseCase]) computes them again
 * with the current one.
 *
 * Such a chunk is stored whole, but no search finds it: its vector has another length, and vectors
 * of different lengths score 0. It arrives with an app update, a restored backup of an older install
 * or an imported file, so this runs again and again rather than once: when the app opens, its service
 * starts, a background run begins, a file is imported, or the Settings screen sees the on-device model
 * take over from another provider.
 *
 * Runs only while the on-device provider serves the memory. Recomputing for OpenAI or an Ollama
 * server sends the text of every fact there; that waits for the user's own **Re-embed**, which the
 * Memory settings recommend in this case as they always have. Chunks already flagged when the user
 * picks such a provider go through it, like the imported ones: the pass serves whichever provider is
 * in use when it runs.
 *
 * @property memoryRepository Backing store that flags the chunks.
 * @property embeddingProviderResolver Tells which provider serves the memory now.
 */
class FlagOutdatedEmbeddingsUseCase @Inject constructor(
    private val memoryRepository: MemoryRepository,
    private val embeddingProviderResolver: EmbeddingProviderResolver,
) {
    /**
     * Flags the chunks; does nothing when there are none or a provider off the device is in use.
     *
     * @return How many chunks it flagged; one flagged before is not counted again.
     */
    suspend operator fun invoke(): Int {
        if (embeddingProviderResolver.resolve().id != EmbeddingProvider.ID_MUSE) return 0
        val flagged = memoryRepository.flagMemoriesForReembedding(REPLACED_MODEL_DIMENSION)
        if (flagged > 0) Timber.i("%d memory chunks have vectors of the replaced on-device model", flagged)
        return flagged
    }

    private companion object {
        /**
         * Length of the replaced model's vectors, which tells them apart: no other provider the app
         * has ever had makes 100 numbers (512, 768 and 1 536).
         */
        const val REPLACED_MODEL_DIMENSION = 100
    }
}
