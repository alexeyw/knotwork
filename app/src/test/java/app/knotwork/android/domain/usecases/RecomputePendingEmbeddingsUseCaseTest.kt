package app.knotwork.android.domain.usecases

import app.knotwork.android.domain.models.MemoryChunk
import app.knotwork.android.domain.repositories.MemoryRepository
import app.knotwork.android.domain.services.EmbeddingProvider
import app.knotwork.android.domain.services.EmbeddingProviderResolver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [RecomputePendingEmbeddingsUseCase] — the background re-embed
 * pass run by the worker.
 */
class RecomputePendingEmbeddingsUseCaseTest {

    private lateinit var repository: MemoryRepository
    private lateinit var resolver: EmbeddingProviderResolver
    private lateinit var provider: EmbeddingProvider
    private lateinit var useCase: RecomputePendingEmbeddingsUseCase

    @Before
    fun setup() {
        repository = mockk()
        resolver = mockk()
        provider = mockk()
        useCase = RecomputePendingEmbeddingsUseCase(repository, resolver)
        coEvery { resolver.resolve() } returns provider
        coEvery { repository.markMemoryReembedded(any(), any(), any()) } returns true
    }

    private fun chunk(id: Long, text: String) =
        MemoryChunk(id = id, text = text, embedding = floatArrayOf(0f), timestamp = id)

    @Test
    fun `returns zero without touching the provider when nothing is pending`() = runTest {
        coEvery { repository.getMemoriesNeedingReembedding() } returns emptyList()

        val repaired = useCase()

        assertEquals(0, repaired)
        coVerify(exactly = 0) { resolver.resolve() }
    }

    @Test
    fun `batch-embeds pending chunks and clears their flags`() = runTest {
        val pending = listOf(chunk(1, "alpha"), chunk(2, "beta"))
        coEvery { repository.getMemoriesNeedingReembedding() } returns pending
        val fresh = listOf(floatArrayOf(1f, 1f), floatArrayOf(2f, 2f))
        coEvery { provider.embed(listOf("alpha", "beta")) } returns fresh

        val repaired = useCase()

        assertEquals(2, repaired)
        coVerify(exactly = 1) { provider.embed(listOf("alpha", "beta")) }
        coVerify(exactly = 1) { repository.markMemoryReembedded(1L, "alpha", fresh[0]) }
        coVerify(exactly = 1) { repository.markMemoryReembedded(2L, "beta", fresh[1]) }
    }

    @Test
    fun `given a chunk edited during the pass when its vector comes back then it is not counted as repaired`() =
        runTest {
            coEvery { repository.getMemoriesNeedingReembedding() } returns listOf(chunk(1, "alpha"), chunk(2, "beta"))
            coEvery { provider.embed(any<List<String>>()) } returns listOf(floatArrayOf(1f), floatArrayOf(2f))
            coEvery { repository.markMemoryReembedded(1L, any(), any()) } returns false

            assertEquals(1, useCase())
        }

    @Test
    fun `skips a batch without writing when the provider returns a misaligned shorter list`() = runTest {
        val pending = listOf(chunk(1, "alpha"), chunk(2, "beta"))
        coEvery { repository.getMemoriesNeedingReembedding() } returns pending
        // Provider violates the index-aligned contract (1 vector for 2 inputs):
        // writing would misalign vectors, so nothing must be persisted.
        coEvery { provider.embed(listOf("alpha", "beta")) } returns listOf(floatArrayOf(1f, 1f))

        val repaired = useCase()

        assertEquals(0, repaired)
        coVerify(exactly = 0) { repository.markMemoryReembedded(any(), any(), any()) }
    }

    @Test
    fun `propagates the batch embedding failure so the worker can retry`() = runTest {
        coEvery { repository.getMemoriesNeedingReembedding() } returns listOf(chunk(1, "alpha"))
        coEvery { provider.embed(any<List<String>>()) } throws RuntimeException("offline")

        var thrown: Throwable? = null
        try {
            useCase()
        } catch (e: RuntimeException) {
            thrown = e
        }

        assertEquals("offline", thrown?.message)
        coVerify(exactly = 0) { repository.markMemoryReembedded(any(), any(), any()) }
    }
}
