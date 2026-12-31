package app.knotwork.android.domain.services

import app.knotwork.android.domain.services.MemorySupersedeFixture.PairClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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
                EmbeddingSimilarityScale(candidate, same, indistinguishable)
            }
        }
    }

    @Test
    fun `given facts merged unread more freely than those a judge reads when created then it is refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            EmbeddingSimilarityScale(supersedeCandidate = 0.8f, sameFact = 0.7f, indistinguishable = 0.9f)
        }
    }

    @Test
    fun `given the bundled encoder's pairs when compared then its scale admits what its KDoc says`() {
        // Given
        val scale = EmbeddingSimilarityScale.UNIVERSAL_SENTENCE_ENCODER

        // When
        val candidates = MemorySupersedeFixture.pairs.groupBy { it.pairClass }
            .mapValues { (_, pairs) -> pairs.count { it.cosine >= scale.supersedeCandidate } to pairs.size }

        // Then
        assertEquals(
            mapOf(
                PairClass.PARAPHRASE to (14 to 14),
                PairClass.CORRECTION to (14 to 15),
                PairClass.DISTINCT to (8 to 12),
                PairClass.UNRELATED to (3 to 6),
            ),
            candidates,
        )
    }
}
