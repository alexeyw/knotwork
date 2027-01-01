package app.knotwork.android.data.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.knotwork.android.data.services.embedding.MuseEmbeddingProvider
import app.knotwork.android.domain.services.MemoryVectorSimilarity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The bundled embedding model on Android's own MediaPipe, which unit tests cannot load: that the
 * asset opens, that its scores are those the thresholds were set on, and that a text the model
 * refuses neither fails nor takes the next one down with it.
 */
@RunWith(AndroidJUnit4::class)
class BundledTextEmbedderTest {

    private val factory = DefaultTextEmbedderFactory(ApplicationProvider.getApplicationContext<Context>())
    private val provider = MuseEmbeddingProvider(MediaPipeTextEmbeddingEngine(factory))

    @Test
    fun oneFactInThreeLanguages_scoresAsOnAComputer() = runBlocking {
        val (english, russian, spanish, otherFact) = provider.embed(
            listOf("Lives in Berlin", "Живёт в Берлине", "Vive en Berlín", "Аллергия на арахис"),
        )

        // The expected scores come from MediaPipe for Python, as the vectors of
        // `supersede_pairs.json` do, on which the thresholds were set.
        assertEquals(provider.dimension, english.size)
        assertEquals(0.836f, MemoryVectorSimilarity.cosine(english, russian), TOLERANCE)
        assertEquals(0.824f, MemoryVectorSimilarity.cosine(english, spanish), TOLERANCE)
        assertEquals(0.088f, MemoryVectorSimilarity.cosine(russian, otherFact), TOLERANCE)
    }

    @Test
    fun longTexts_areEmbeddedWhateverTheirCharacters() = runBlocking {
        val inLetters = provider.embed("ы".repeat(5_000))
        // One character the tokenizer turns into eighteen: 2 000 of them are past the model's input.
        val expanding = provider.embed(String(Character.toChars(0xFDFA)).repeat(5_000))
        val next = provider.embed("Lives in Berlin")

        listOf(inLetters, expanding, next).forEach { assertEquals(provider.dimension, it.size) }
        assertEquals(0.836f, MemoryVectorSimilarity.cosine(next, provider.embed("Живёт в Берлине")), TOLERANCE)
    }

    /** Fails once MediaPipe takes such a text, which makes the shorter retry unnecessary. */
    @Test
    fun aTextPastTheInput_breaksTheEmbedderItWasGivenTo() {
        factory.create().let { embedder ->
            val tooLong = runCatching { embedder.embed(String(Character.toChars(0xFDFA)).repeat(2_000)) }
            val next = runCatching { embedder.embed("Lives in Berlin") }

            assertTrue("a text past the input was embedded", tooLong.isFailure)
            assertTrue("the embedder recovered by itself", next.isFailure)
        }
    }

    private companion object {
        /** Processors round differently. */
        const val TOLERANCE = 0.02f
    }
}
