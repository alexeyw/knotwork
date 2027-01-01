package app.knotwork.android.domain.usecases

import app.knotwork.android.domain.memoryio.MemoryJsonSerializer
import app.knotwork.android.domain.models.MemoryChunk
import app.knotwork.android.domain.models.MemoryExportDocument
import app.knotwork.android.domain.models.MemoryImportOutcome
import app.knotwork.android.domain.models.MemoryImportStrategy
import app.knotwork.android.domain.models.MemorySource
import app.knotwork.android.domain.models.MemoryVersion
import app.knotwork.android.domain.models.MemoryWithHistory
import app.knotwork.android.domain.repositories.MemoryRepository
import app.knotwork.android.domain.services.EmbeddingProvider
import app.knotwork.android.domain.services.EmbeddingProviderResolver
import app.knotwork.android.domain.services.MemoryReembedScheduler
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [MemoryImportUseCase] — Merge / Replace strategies, the
 * provider-mismatch re-embed scheduling, and the empty-document Replace guard.
 */
class MemoryImportUseCaseTest {

    private lateinit var repository: MemoryRepository
    private lateinit var resolver: EmbeddingProviderResolver
    private lateinit var scheduler: MemoryReembedScheduler
    private lateinit var useCase: MemoryImportUseCase

    @Before
    fun setup() {
        repository = mockk()
        resolver = mockk()
        scheduler = mockk(relaxed = true)
        useCase = MemoryImportUseCase(repository, resolver, scheduler)
        coEvery { repository.insertImportedMemories(any(), any()) } returns Result.success(Unit)
        coEvery { repository.replaceImportedMemories(any(), any()) } returns Result.success(Unit)
        // Default: retrieval resolves to the on-device provider.
        resolveActiveProviderTo(EmbeddingProvider.ID_MUSE)
    }

    /**
     * Stubs the resolver to report [id] as the provider retrieval will actually
     * use — the seam the import decision keys off, not the raw persisted setting.
     */
    private fun resolveActiveProviderTo(id: String) {
        val provider = mockk<EmbeddingProvider> { every { this@mockk.id } returns id }
        coEvery { resolver.resolve() } returns provider
    }

    /** The import's result, for the cases where the store accepts it. */
    private suspend fun MemoryImportUseCase.importOrThrow(
        document: MemoryExportDocument,
        strategy: MemoryImportStrategy,
    ) = import(document, strategy).getOrThrow()

    private fun chunk(id: Long) = MemoryChunk(id = id, text = "t$id", embedding = floatArrayOf(0.1f), timestamp = id)

    private fun document(providerId: String, chunks: List<MemoryChunk>) =
        MemoryExportDocument(embeddingProviderId = providerId, exportedAt = 0L, chunks = chunks)

    @Test
    fun `parse delegates to the serializer`() {
        val doc = document(EmbeddingProvider.ID_MUSE, listOf(chunk(1)))
        val json = MemoryJsonSerializer.serialize(doc.chunks, EmbeddingProvider.ID_MUSE, 0L)
        assertTrue(useCase.parse(json) is MemoryImportOutcome.Success)
    }

    @Test
    fun `Merge inserts only chunks whose id is not already present`() = runTest {
        coEvery { repository.getExistingMemoryIds() } returns setOf(1L, 2L)
        val captured = slot<List<MemoryWithHistory>>()
        coEvery { repository.insertImportedMemories(capture(captured), any()) } returns Result.success(Unit)

        val doc = document(EmbeddingProvider.ID_MUSE, listOf(chunk(1), chunk(3)))
        val result = useCase.importOrThrow(doc, MemoryImportStrategy.Merge)

        assertEquals(1, result.imported)
        assertEquals(1, result.skipped)
        assertEquals(listOf(3L), captured.captured.map { it.chunk.id })
        coVerify(exactly = 0) { repository.replaceImportedMemories(any(), any()) }
    }

    @Test
    fun `given a file with history when Merge imports then each chunk carries its versions to the store`() = runTest {
        // Given
        coEvery { repository.getExistingMemoryIds() } returns setOf(1L)
        val captured = slot<List<MemoryWithHistory>>()
        coEvery { repository.insertImportedMemories(capture(captured), any()) } returns Result.success(Unit)
        val earlier = MemoryVersion(
            id = 0L,
            chunkId = 0L,
            text = "Prefers coffee",
            source = MemorySource.Manual,
            tags = emptyList(),
            capturedAt = 1L,
            replacedAt = 2L,
        )
        val doc = MemoryExportDocument(
            embeddingProviderId = EmbeddingProvider.ID_MUSE,
            exportedAt = 0L,
            chunks = listOf(chunk(1), chunk(3)),
            histories = listOf(listOf(earlier), listOf(earlier.copy(text = "Prefers juice"))),
        )

        // When
        useCase.importOrThrow(doc, MemoryImportStrategy.Merge)

        // Then — the skipped chunk's history is skipped with it.
        assertEquals(listOf(3L), captured.captured.map { it.chunk.id })
        assertEquals(listOf("Prefers juice"), captured.captured.single().history.map { it.text })
    }

    @Test
    fun `Merge always inserts id-less chunks`() = runTest {
        coEvery { repository.getExistingMemoryIds() } returns setOf(1L)
        val captured = slot<List<MemoryWithHistory>>()
        coEvery { repository.insertImportedMemories(capture(captured), any()) } returns Result.success(Unit)

        // Two id-less (id == 0) chunks must both be inserted (Room auto-assigns
        // fresh keys); dedupById keeps every id-0 chunk rather than collapsing.
        val doc = document(EmbeddingProvider.ID_MUSE, listOf(chunk(0), chunk(0)))
        val result = useCase.importOrThrow(doc, MemoryImportStrategy.Merge)

        assertEquals(2, result.imported)
        assertEquals(2, captured.captured.size)
    }

    @Test
    fun `Replace dedupes file-internal duplicate ids so the count matches stored rows`() = runTest {
        val captured = slot<List<MemoryWithHistory>>()
        coEvery { repository.replaceImportedMemories(capture(captured), any()) } returns Result.success(Unit)

        // Two chunks share id=5; @Insert REPLACE would collapse them to one row,
        // so imported must report 1, not 2.
        val doc = document(EmbeddingProvider.ID_MUSE, listOf(chunk(5), chunk(5), chunk(6)))
        val result = useCase.importOrThrow(doc, MemoryImportStrategy.Replace)

        assertEquals(2, result.imported)
        assertEquals(1, result.skipped)
        assertEquals(listOf(5L, 6L), captured.captured.map { it.chunk.id })
    }

    @Test
    fun `Replace transactionally replaces with every chunk`() = runTest {
        val captured = slot<List<MemoryWithHistory>>()
        coEvery { repository.replaceImportedMemories(capture(captured), any()) } returns Result.success(Unit)

        val doc = document(EmbeddingProvider.ID_MUSE, listOf(chunk(1), chunk(2)))
        val result = useCase.importOrThrow(doc, MemoryImportStrategy.Replace)

        assertEquals(2, result.imported)
        assertEquals(0, result.skipped)
        assertEquals(listOf(1L, 2L), captured.captured.map { it.chunk.id })
        coVerify(exactly = 1) { repository.replaceImportedMemories(any(), any()) }
    }

    @Test
    fun `Replace with an empty document leaves the store untouched`() = runTest {
        val doc = document(EmbeddingProvider.ID_MUSE, emptyList())

        val result = useCase.importOrThrow(doc, MemoryImportStrategy.Replace)

        assertEquals(0, result.imported)
        coVerify(exactly = 0) { repository.replaceImportedMemories(any(), any()) }
        coVerify(exactly = 0) { repository.insertImportedMemories(any(), any()) }
        coVerify(exactly = 0) { scheduler.schedule() }
    }

    @Test
    fun `provider mismatch flags re-embedding and schedules the background pass`() = runTest {
        val needsFlag = slot<Boolean>()
        coEvery { repository.replaceImportedMemories(any(), capture(needsFlag)) } returns Result.success(Unit)

        val result = useCase.importOrThrow(
            document("openai_3_small", listOf(chunk(1))),
            MemoryImportStrategy.Replace,
        )

        assertTrue(result.needsReembedding)
        assertTrue(needsFlag.captured)
        coVerify(exactly = 1) { scheduler.schedule() }
    }

    @Test
    fun `given a file of an install with the replaced on-device model when imported then its facts are re-embedded`() =
        runTest {
            // Exports of 0.15.0 and earlier name their on-device provider "use".
            val result = useCase.importOrThrow(document("use", listOf(chunk(1))), MemoryImportStrategy.Replace)

            assertTrue(result.needsReembedding)
            coVerify(exactly = 1) { scheduler.schedule() }
        }

    @Test
    fun `matching provider does not schedule a re-embed`() = runTest {
        coEvery { repository.replaceImportedMemories(any(), capture(slot())) } returns Result.success(Unit)

        val result = useCase.importOrThrow(
            document(EmbeddingProvider.ID_MUSE, listOf(chunk(1))),
            MemoryImportStrategy.Replace,
        )

        assertFalse(result.needsReembedding)
        coVerify(exactly = 0) { scheduler.schedule() }
    }

    @Test
    fun `given a file that names today's provider when imported then vectors of the replaced model are looked for`() =
        runTest {
            // Exported after an app update and before that install had recomputed its memories.
            useCase.importOrThrow(document(EmbeddingProvider.ID_MUSE, listOf(chunk(1))), MemoryImportStrategy.Replace)

            coVerifyOrder {
                repository.replaceImportedMemories(any(), any())
                scheduler.rearmIfPending()
            }
        }

    @Test
    fun `mismatch with nothing inserted does not schedule`() = runTest {
        coEvery { repository.getExistingMemoryIds() } returns setOf(1L)

        // All incoming chunks are duplicates, so nothing lands and no re-embed
        // is needed despite the provider mismatch.
        val result = useCase.importOrThrow(
            document("openai_3_small", listOf(chunk(1))),
            MemoryImportStrategy.Merge,
        )

        assertEquals(0, result.imported)
        assertFalse(result.needsReembedding)
        coVerify(exactly = 0) { scheduler.schedule() }
    }

    @Test
    fun `flags re-embedding against the resolved provider when the selection falls back`() = runTest {
        // The user selected openai_3_small but it is unavailable (no API key), so
        // the resolver falls back on the device — exactly what queries embed with. An
        // openai_3_small-stamped file therefore IS a mismatch and must be flagged,
        // even though the raw persisted setting would have "matched" the file.
        resolveActiveProviderTo(EmbeddingProvider.ID_MUSE)
        coEvery { repository.replaceImportedMemories(any(), capture(slot())) } returns Result.success(Unit)

        val result = useCase.importOrThrow(
            document(EmbeddingProvider.ID_OPENAI_3_SMALL, listOf(chunk(1))),
            MemoryImportStrategy.Replace,
        )

        assertTrue(result.needsReembedding)
        coVerify(exactly = 1) { scheduler.schedule() }
    }

    @Test
    fun `does not flag re-embedding when the resolved provider matches the file`() = runTest {
        // Selection resolves to openai_3_small (key configured) and the file was
        // exported under the same provider, so the vectors are already compatible.
        resolveActiveProviderTo(EmbeddingProvider.ID_OPENAI_3_SMALL)
        coEvery { repository.replaceImportedMemories(any(), capture(slot())) } returns Result.success(Unit)

        val result = useCase.importOrThrow(
            document(EmbeddingProvider.ID_OPENAI_3_SMALL, listOf(chunk(1))),
            MemoryImportStrategy.Replace,
        )

        assertFalse(result.needsReembedding)
        coVerify(exactly = 0) { scheduler.schedule() }
    }

    @Test
    fun `isProviderMismatched follows the resolved provider not the file stamp`() = runTest {
        resolveActiveProviderTo(EmbeddingProvider.ID_MUSE)

        assertTrue(useCase.isProviderMismatched(document(EmbeddingProvider.ID_OPENAI_3_SMALL, emptyList())))
        assertFalse(useCase.isProviderMismatched(document(EmbeddingProvider.ID_MUSE, emptyList())))
    }

    @Test
    fun `given the store refuses a merge when importing then a failure comes back and nothing is scheduled`() =
        runTest {
            resolveActiveProviderTo("openai")
            coEvery { repository.getExistingMemoryIds() } returns emptySet()
            val refusal = IllegalStateException("disk I/O error")
            coEvery { repository.insertImportedMemories(any(), any()) } returns Result.failure(refusal)

            val result = useCase.import(
                document(EmbeddingProvider.ID_MUSE, listOf(chunk(1))),
                MemoryImportStrategy.Merge,
            )

            assertEquals(refusal, result.exceptionOrNull())
            coVerify(exactly = 0) { scheduler.schedule() }
        }

    @Test
    fun `given the store refuses a replace when importing then a failure comes back`() = runTest {
        val refusal = IllegalStateException("disk I/O error")
        coEvery { repository.replaceImportedMemories(any(), any()) } returns Result.failure(refusal)

        val result = useCase.import(document(EmbeddingProvider.ID_MUSE, listOf(chunk(1))), MemoryImportStrategy.Replace)

        assertEquals(refusal, result.exceptionOrNull())
    }
}
