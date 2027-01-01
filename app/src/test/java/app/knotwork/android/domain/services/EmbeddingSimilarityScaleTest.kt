package app.knotwork.android.domain.services

import app.knotwork.android.domain.services.MemorySupersedeFixture.PairClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [EmbeddingSimilarityScale]: the values it refuses, and what the shipped
 * scale admits on the vectors recorded from the bundled embedder.
 */
class EmbeddingSimilarityScaleTest {

    @Test
    fun `given a threshold outside the range of a similarity when created then it is refused`() {
        listOf(
            Triple(0f, 0.9f, 0.9f),
            Triple(0.9f, 1.01f, 0.9f),
            Triple(0.9f, 0.9f, -0.1f),
            Triple(0.9f, 0.9f, Float.NaN),
        ).forEach { (candidate, same, indistinguishable) ->
            assertThrows(IllegalArgumentException::class.java) {
                scale(candidate, same, indistinguishable)
            }
        }
    }

    @Test
    fun `given facts merged unread more freely than those a judge reads when created then it is refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            scale(supersedeCandidate = 0.8f, sameFact = 0.7f, indistinguishable = 0.9f)
        }
    }

    @Test
    fun `given a search default the user could not set when created then it is refused`() {
        listOf(0.29f, 0.91f).forEach { searchDefault ->
            assertThrows(IllegalArgumentException::class.java) { scale(searchDefault = searchDefault) }
        }
    }

    private fun scale(
        supersedeCandidate: Float = 0.9f,
        sameFact: Float = 0.9f,
        indistinguishable: Float = 0.9f,
        searchDefault: Float = 0.5f,
    ) = EmbeddingSimilarityScale(
        supersedeCandidate = supersedeCandidate,
        sameFact = sameFact,
        indistinguishable = indistinguishable,
        searchDefault = searchDefault,
        searchRange = 0.3f..0.9f,
    )

    @Test
    fun `given the bundled encoder's pairs when compared then its scale admits what its KDoc says`() {
        // Given
        val scale = EmbeddingSimilarityScale.MULTILINGUAL_SENTENCE_ENCODER

        // When
        val candidates = admitted(scale.supersedeCandidate)
        val takenForOne = admitted(scale.sameFact)

        // Then
        assertEquals(
            mapOf(
                PairClass.PARAPHRASE to (15 to 16),
                PairClass.CORRECTION to (17 to 17),
                PairClass.DISTINCT to (8 to 14),
                PairClass.UNRELATED to (0 to 9),
            ),
            candidates,
        )
        assertEquals(
            mapOf(
                PairClass.PARAPHRASE to (6 to 16),
                PairClass.CORRECTION to (2 to 17),
                PairClass.DISTINCT to (0 to 14),
                PairClass.UNRELATED to (0 to 9),
            ),
            takenForOne,
        )
    }

    @Test
    fun `given two look-alike facts of one day when compared then the bundled encoder cannot vouch for either`() {
        val appointments = MemorySupersedeFixture.pairs.single { it.id == "distinct-appointments" }

        val cosine = MemoryVectorSimilarity.cosine(
            MemorySupersedeFixture.vector(appointments.stored),
            MemorySupersedeFixture.vector(appointments.incoming),
        )

        assertTrue(
            cosine.toString(),
            cosine >= EmbeddingSimilarityScale.MULTILINGUAL_SENTENCE_ENCODER.indistinguishable,
        )
    }

    /** How many of the recorded pairs of each class reach [threshold], and how many there are. */
    private fun admitted(threshold: Float): Map<PairClass, Pair<Int, Int>> =
        MemorySupersedeFixture.pairs.groupBy { it.pairClass }
            .mapValues { (_, pairs) -> pairs.count { it.cosine >= threshold } to pairs.size }
}
