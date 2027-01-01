package app.knotwork.android.data.repositories

import androidx.room.Room
import app.knotwork.android.data.local.AppDatabase
import app.knotwork.android.data.local.Converters
import app.knotwork.android.data.local.EmbeddingBlobCodec
import app.knotwork.android.data.local.models.MemoryChunkEntity
import app.knotwork.android.domain.models.MemorySource
import app.knotwork.android.domain.repositories.MemorySettings
import app.knotwork.android.domain.services.EmbeddingProvider
import app.knotwork.android.domain.services.EmbeddingProviderResolver
import app.knotwork.android.domain.services.EmbeddingSimilarityScale
import app.knotwork.android.domain.services.MemoryReranker
import app.knotwork.android.domain.services.MemorySearchStatsTracker
import app.knotwork.android.domain.services.MemorySupersedeFixture
import app.knotwork.android.domain.usecases.FlagOutdatedEmbeddingsUseCase
import app.knotwork.android.domain.usecases.RecomputePendingEmbeddingsUseCase
import app.knotwork.android.domain.usecases.RetrieveRelevantMemoryUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * What happens to the memory of an install that had the English on-device model (up to 0.15.0): its
 * facts carry vectors of 100 numbers, which the multilingual model's 512 cannot be compared with.
 *
 * Runs the real use cases over a real in-memory database, with the vectors recorded from the
 * bundled model.
 */
@RunWith(RobolectricTestRunner::class)
class ReplacedModelTransitionTest {

    private lateinit var database: AppDatabase
    private lateinit var repository: MemoryRepositoryImpl
    private lateinit var flagOutdatedEmbeddings: FlagOutdatedEmbeddingsUseCase
    private lateinit var recomputePendingEmbeddings: RecomputePendingEmbeddingsUseCase
    private lateinit var retrieve: RetrieveRelevantMemoryUseCase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = MemoryRepositoryImpl(database.memoryDao(), Converters(), database.memoryHistoryDao())

        val provider = mockk<EmbeddingProvider> {
            every { id } returns EmbeddingProvider.ID_MUSE
            every { similarityScale } returns EmbeddingSimilarityScale.MULTILINGUAL_SENTENCE_ENCODER
            coEvery { embed(any<String>()) } answers { MemorySupersedeFixture.vector(firstArg()) }
            coEvery { embed(any<List<String>>()) } answers {
                firstArg<List<String>>().map(MemorySupersedeFixture::vector)
            }
        }
        val resolver = mockk<EmbeddingProviderResolver> { coEvery { resolve() } returns provider }
        val settings = mockk<MemorySettings> {
            every { memorySearchTopK } returns flowOf(5)
            every { memorySearchThreshold(EmbeddingProvider.ID_MUSE) } returns flowOf(null)
            every { memoryRecencyHalfLifeDays } returns flowOf(30)
        }
        flagOutdatedEmbeddings = FlagOutdatedEmbeddingsUseCase(repository, resolver)
        recomputePendingEmbeddings = RecomputePendingEmbeddingsUseCase(repository, resolver)
        retrieve = RetrieveRelevantMemoryUseCase(
            embeddingProviderResolver = resolver,
            memoryRepository = repository,
            memoryReranker = MemoryReranker(),
            memorySettings = settings,
            memorySearchStatsTracker = MemorySearchStatsTracker(),
        )
    }

    @After
    fun tearDown() = database.close()

    private suspend fun store(id: Long, text: String, vector: FloatArray, isPinned: Boolean = false) {
        database.memoryDao().insertMemory(
            MemoryChunkEntity(
                id = id,
                text = text,
                embedding = EmbeddingBlobCodec.encode(vector),
                timestamp = id,
                isPinned = isPinned,
                source = MemorySource.Manual,
                tagsCsv = "home",
                useCount = 3,
                lastUsedAt = 5L,
                needsReembedding = false,
            ),
        )
    }

    /** A vector as long as the replaced model's. Its numbers do not matter: they fit nothing any more. */
    private fun replacedModelVector() = FloatArray(100) { 0.1f }

    @Test
    fun `given facts of the replaced model when recomputed then a question in another language finds them`() = runTest {
        // Given
        store(id = 1, text = "Lives in Berlin", vector = replacedModelVector(), isPinned = false)
        store(id = 2, text = "Is allergic to peanuts", vector = replacedModelVector())
        assertEquals("found by a vector of another length", emptyList<Long>(), found("Живёт в Берлине"))

        // When
        flagOutdatedEmbeddings()
        val recomputed = recomputePendingEmbeddings()

        // Then
        assertEquals(2, recomputed)
        assertEquals(1L, found("Живёт в Берлине").first())
        assertEquals(0, repository.countMemoriesNeedingReembedding())
    }

    @Test
    fun `given a pinned fact of the replaced model when recomputed then only its vector changes`() = runTest {
        // Given
        store(id = 7, text = "Lives in Berlin", vector = replacedModelVector(), isPinned = true)
        val before = database.memoryDao().getAllMemories().single()

        // When
        flagOutdatedEmbeddings()
        recomputePendingEmbeddings()

        // Then
        val after = database.memoryDao().getAllMemories().single()
        assertEquals(before.copy(embedding = after.embedding), after)
        assertFalse(before.embedding.contentEquals(after.embedding))
    }

    @Test
    fun `given vectors of the providers in use when flagging then none of them is touched`() = runTest {
        // Given — the on-device model, Ollama, OpenAI, and the marker of a vector that could not be read.
        listOf(512, 768, 1_536, 0).forEachIndexed { index, length ->
            store(id = index + 1L, text = "Lives in Berlin", vector = FloatArray(length) { 0.1f })
        }

        // When
        flagOutdatedEmbeddings()

        // Then
        assertEquals(0, repository.countMemoriesNeedingReembedding())
    }

    @Test
    fun `given facts already flagged when flagged again then they are not counted twice`() = runTest {
        store(id = 1, text = "Lives in Berlin", vector = replacedModelVector())

        assertEquals(1, repository.flagMemoriesForReembedding(dimension = 100))
        assertEquals(0, repository.flagMemoriesForReembedding(dimension = 100))
        assertEquals(1, repository.countMemoriesNeedingReembedding())
    }

    @Test
    fun `given a fact edited while the pass runs when its old text is embedded then the new vector stays`() = runTest {
        // Given — the pass has read the fact, and the user changes it before the vector is written.
        store(id = 1, text = "Lives in Berlin", vector = replacedModelVector())
        flagOutdatedEmbeddings()
        val read = repository.getMemoriesNeedingReembedding().single()
        val edited = "Is allergic to peanuts"
        repository.updateMemoryWithTags(1, edited, MemorySupersedeFixture.vector(edited), listOf("health"))

        // When
        val stored = repository.markMemoryReembedded(1, read.text, MemorySupersedeFixture.vector(read.text))

        // Then
        assertFalse(stored)
        val chunk = repository.getAllMemories().single()
        assertEquals(edited, chunk.text)
        assertArrayEquals(MemorySupersedeFixture.vector(edited), chunk.embedding, 0f)
        assertEquals("an edited fact needs no recomputing", 0, repository.countMemoriesNeedingReembedding())
    }

    private suspend fun found(question: String): List<Long> = retrieve(question).map { it.id }
}
