package app.knotwork.android.domain.usecases

import app.knotwork.android.domain.repositories.MemoryRepository
import app.knotwork.android.domain.services.EmbeddingProvider
import app.knotwork.android.domain.services.EmbeddingProviderResolver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [FlagOutdatedEmbeddingsUseCase]. What the flagging does to stored chunks is shown
 * on a real database by `ReplacedModelTransitionTest`.
 */
class FlagOutdatedEmbeddingsUseCaseTest {

    private val repository = mockk<MemoryRepository>()
    private val resolver = mockk<EmbeddingProviderResolver>()
    private val flagOutdatedEmbeddings = FlagOutdatedEmbeddingsUseCase(repository, resolver)

    private fun resolveTo(providerId: String) {
        coEvery { resolver.resolve() } returns mockk { every { id } returns providerId }
    }

    @Test
    fun `given the on-device provider when invoked then the vectors of the replaced model are flagged`() = runTest {
        resolveTo(EmbeddingProvider.ID_MUSE)
        coEvery { repository.flagMemoriesForReembedding(any()) } returns 3

        assertEquals(3, flagOutdatedEmbeddings())

        coVerify(exactly = 1) { repository.flagMemoriesForReembedding(dimension = 100) }
    }

    @Test
    fun `given a provider over the network when invoked then no chunk is flagged and no text leaves unasked`() =
        runTest {
            listOf(EmbeddingProvider.ID_OPENAI_3_SMALL, EmbeddingProvider.ID_OLLAMA).forEach { id ->
                resolveTo(id)

                assertEquals(id, 0, flagOutdatedEmbeddings())
            }

            coVerify(exactly = 0) { repository.flagMemoriesForReembedding(any()) }
        }
}
