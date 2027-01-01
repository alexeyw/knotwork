package app.knotwork.android.domain.usecases

import app.knotwork.android.domain.models.CloudProvider
import app.knotwork.android.domain.repositories.ApiKeyRepository
import app.knotwork.android.domain.repositories.MemorySettings
import app.knotwork.android.domain.repositories.NetworkSettings
import app.knotwork.android.domain.services.EmbeddingProvider
import app.knotwork.android.domain.services.EmbeddingProviderResolver
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Unit tests for [ObserveEmbeddingProviderUseCase]: what makes another provider serve the memory. */
@OptIn(ExperimentalCoroutinesApi::class)
class ObserveEmbeddingProviderUseCaseTest {

    private val selected = MutableStateFlow(EmbeddingProvider.ID_MUSE)
    private val openAiKey = MutableStateFlow<String?>(null)
    private val ollamaUrl = MutableStateFlow<String?>(null)
    private val blockNetwork = MutableStateFlow(false)
    private val approvedOrigins = MutableStateFlow(emptySet<String>())

    private val memorySettings = mockk<MemorySettings> { every { activeEmbeddingProviderId } returns selected }
    private val providers = mapOf(
        EmbeddingProvider.ID_MUSE to provider(EmbeddingProvider.ID_MUSE) { true },
        EmbeddingProvider.ID_OPENAI_3_SMALL to provider(EmbeddingProvider.ID_OPENAI_3_SMALL) {
            openAiKey.value != null && !blockNetwork.value
        },
        EmbeddingProvider.ID_OLLAMA to provider(EmbeddingProvider.ID_OLLAMA) {
            ollamaUrl.value in approvedOrigins.value
        },
    )
    private val observe = ObserveEmbeddingProviderUseCase(
        embeddingProviderResolver = EmbeddingProviderResolver(providers, memorySettings),
        memorySettings = memorySettings,
        apiKeyRepository = mockk<ApiKeyRepository> {
            every { getApiKey(CloudProvider.OPENAI) } returns openAiKey
            every { getBaseUrl(CloudProvider.OLLAMA) } returns ollamaUrl
        },
        networkSettings = mockk<NetworkSettings> {
            every { blockNetworkFromLocalModel } returns blockNetwork
            every { approvedCleartextOrigins } returns approvedOrigins
        },
    )

    private fun provider(providerId: String, available: () -> Boolean) = mockk<EmbeddingProvider> {
        every { id } returns providerId
        coEvery { isAvailable() } answers { available() }
    }

    /** The ids seen from the start, collected eagerly. */
    private fun TestScope.seen(): List<String> {
        val providersSeen = mutableListOf<EmbeddingProvider>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { observe().toList(providersSeen) }
        return object : AbstractList<String>() {
            override val size get() = providersSeen.size
            override fun get(index: Int) = providersSeen[index].id
        }
    }

    @Test
    fun `given OpenAI is selected when its key comes and goes then the on-device provider stands in without one`() =
        runTest {
            selected.value = EmbeddingProvider.ID_OPENAI_3_SMALL
            val seen = seen()

            openAiKey.value = "key"
            openAiKey.value = null

            assertEquals(
                listOf(EmbeddingProvider.ID_MUSE, EmbeddingProvider.ID_OPENAI_3_SMALL, EmbeddingProvider.ID_MUSE),
                seen,
            )
        }

    @Test
    fun `given OpenAI answers when the network is blocked for the local model then the on-device provider does`() =
        runTest {
            openAiKey.value = "key"
            selected.value = EmbeddingProvider.ID_OPENAI_3_SMALL
            val seen = seen()

            blockNetwork.value = true

            assertEquals(listOf(EmbeddingProvider.ID_OPENAI_3_SMALL, EmbeddingProvider.ID_MUSE), seen)
        }

    @Test
    fun `given Ollama is selected when its address is entered and approved then it answers`() = runTest {
        selected.value = EmbeddingProvider.ID_OLLAMA
        val seen = seen()

        ollamaUrl.value = "http://192.168.1.2:11434"
        approvedOrigins.value = setOf("http://192.168.1.2:11434")

        assertEquals(listOf(EmbeddingProvider.ID_MUSE, EmbeddingProvider.ID_OLLAMA), seen)
    }

    @Test
    fun `given the on-device provider in use when a setting changes that does not matter to it then nothing repeats`() =
        runTest {
            val seen = seen()

            openAiKey.value = "key"
            blockNetwork.value = true

            assertEquals(listOf(EmbeddingProvider.ID_MUSE), seen)
        }
}
