package app.knotwork.android.domain.usecases

import app.knotwork.android.domain.models.CloudProvider
import app.knotwork.android.domain.repositories.ApiKeyRepository
import app.knotwork.android.domain.repositories.MemorySettings
import app.knotwork.android.domain.repositories.NetworkSettings
import app.knotwork.android.domain.services.EmbeddingProvider
import app.knotwork.android.domain.services.EmbeddingProviderResolver
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/**
 * Follows the embedding provider that serves the long-term memory.
 *
 * It is not always the one the user selected: with no API key, or with "Block network from local
 * model" on, the on-device provider answers instead. [EmbeddingProviderResolver] decides that, and
 * this asks it again whenever something its answer depends on changes.
 *
 * @property embeddingProviderResolver Decides which provider serves the memory.
 * @property memorySettings Source of the selected provider.
 * @property apiKeyRepository Source of the OpenAI key and the Ollama address.
 * @property networkSettings Source of the network restriction and the approved cleartext addresses.
 */
class ObserveEmbeddingProviderUseCase @Inject constructor(
    private val embeddingProviderResolver: EmbeddingProviderResolver,
    private val memorySettings: MemorySettings,
    private val apiKeyRepository: ApiKeyRepository,
    private val networkSettings: NetworkSettings,
) {
    /**
     * @return The provider in use now and after every change of it; the same one is not repeated.
     */
    operator fun invoke(): Flow<EmbeddingProvider> = combine(
        memorySettings.activeEmbeddingProviderId,
        apiKeyRepository.getApiKey(CloudProvider.OPENAI),
        apiKeyRepository.getBaseUrl(CloudProvider.OLLAMA),
        networkSettings.blockNetworkFromLocalModel,
        networkSettings.approvedCleartextOrigins,
    ) { _, _, _, _, _ -> }
        .map { embeddingProviderResolver.resolve() }
        .distinctUntilChangedBy { it.id }
}
