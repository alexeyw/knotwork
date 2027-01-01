package app.knotwork.android.data.engine

import app.knotwork.android.data.engine.MediaPipeTextEmbeddingEngine.Companion.MAX_TEXT_CHARS
import app.knotwork.android.data.engine.MediaPipeTextEmbeddingEngine.Companion.SAFE_TEXT_CHARS
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Unit tests for [MediaPipeTextEmbeddingEngine] over a fake model. That the bundled model behaves
 * as the fake does — takes [MAX_TEXT_CHARS] characters, breaks for good on a text it refuses — is
 * the instrumented `BundledTextEmbedderTest`'s to show.
 */
class MediaPipeTextEmbeddingEngineTest {

    /** Remembers what was asked of the model; like MediaPipe's, it is broken by a text it refuses. */
    private class FakeModel(private val refuses: (String) -> Boolean, private val closingFails: Boolean) :
        LoadedTextEmbedder {
        val texts = mutableListOf<String>()
        var closed = false
        private var failure: IllegalArgumentException? = null

        override fun embed(text: String): FloatArray {
            texts += text
            if (refuses(text)) failure = failure ?: IllegalArgumentException("refused: $text")
            failure?.let { throw it }
            return floatArrayOf(text.length.toFloat())
        }

        override fun close() {
            closed = true
            if (closingFails) error("close failed")
        }
    }

    private class FakeFactory(
        private val refuses: (String) -> Boolean = { false },
        private val closingFails: Boolean = false,
    ) : TextEmbedderFactory {
        val models = mutableListOf<FakeModel>()

        override fun create(): LoadedTextEmbedder = FakeModel(refuses, closingFails).also { models += it }
    }

    @Test
    fun `given several texts when embedded then the model is loaded once and reads each`() = runTest {
        // Given
        val factory = FakeFactory()
        val engine = MediaPipeTextEmbeddingEngine(factory)
        assertEquals("the model is loaded before the first text", 0, factory.models.size)

        // When
        val vector = engine.generateEmbedding("Lives in Berlin")
        engine.generateEmbedding("Живёт в Берлине")

        // Then
        assertArrayEquals(floatArrayOf(15f), vector, 0f)
        assertEquals(listOf("Lives in Berlin", "Живёт в Берлине"), factory.models.single().texts)
    }

    @Test
    fun `given a text at the limit and one past it when embedded then only the longer one is cut`() = runTest {
        // Given
        val factory = FakeFactory()
        val engine = MediaPipeTextEmbeddingEngine(factory)
        val whole = "a".repeat(MAX_TEXT_CHARS)

        // When
        engine.generateEmbedding(whole)
        engine.generateEmbedding(whole + "b")

        // Then
        assertEquals(listOf(whole, whole), factory.models.single().texts)
    }

    @Test
    fun `given a surrogate pair across the limit when embedded then the pair is left out whole`() = runTest {
        // Given
        val factory = FakeFactory()
        val beginning = "a".repeat(MAX_TEXT_CHARS - 1)

        // When
        MediaPipeTextEmbeddingEngine(factory).generateEmbedding(beginning + String(Character.toChars(0x1F600)) + "b")

        // Then
        assertEquals(beginning, factory.models.single().texts.single())
    }

    @Test
    fun `given a text the model refuses when another follows then it is embedded by a newly loaded model`() = runTest {
        // Given
        val factory = FakeFactory(refuses = { it == "bad" })
        val engine = MediaPipeTextEmbeddingEngine(factory)

        // When
        val failure = failureOf { engine.generateEmbedding("bad") }
        val vector = engine.generateEmbedding("good")

        // Then
        assertEquals("refused: bad", failure.message)
        assertEquals(listOf(true, false), factory.models.map { it.closed })
        assertArrayEquals(floatArrayOf(4f), vector, 0f)
    }

    @Test
    fun `given closing the broken model fails too when a text is refused then the first failure is the one thrown`() =
        runTest {
            // Given
            val factory = FakeFactory(refuses = { it == "bad" }, closingFails = true)
            val engine = MediaPipeTextEmbeddingEngine(factory)

            // When
            val failure = failureOf { engine.generateEmbedding("bad") }
            engine.generateEmbedding("good")

            // Then
            assertEquals("refused: bad", failure.message)
            assertEquals(2, factory.models.size)
        }

    @Test
    fun `given the model does not load when a text is embedded then the next one tries again`() = runTest {
        // Given
        val working = FakeFactory()
        var attempts = 0
        val engine = MediaPipeTextEmbeddingEngine(
            object : TextEmbedderFactory {
                override fun create(): LoadedTextEmbedder {
                    attempts++
                    if (attempts == 1) error("cannot open the model")
                    return working.create()
                }
            },
        )

        // When — a text long enough to be cut, were it the text that failed.
        val failure = failureOf { engine.generateEmbedding("a".repeat(SAFE_TEXT_CHARS + 1)) }
        engine.generateEmbedding("second")

        // Then
        assertEquals("cannot open the model", failure.message)
        assertEquals(listOf("second"), working.models.single().texts)
    }

    @Test
    fun `given a text too long for the model when embedded then its beginning is embedded instead`() = runTest {
        // Given
        val factory = FakeFactory(refuses = { it.length > SAFE_TEXT_CHARS })
        val text = "a".repeat(SAFE_TEXT_CHARS) + "b"

        // When
        val vector = MediaPipeTextEmbeddingEngine(factory).generateEmbedding(text)

        // Then
        assertArrayEquals(floatArrayOf(SAFE_TEXT_CHARS.toFloat()), vector, 0f)
        assertEquals(listOf(listOf(text), listOf("a".repeat(SAFE_TEXT_CHARS))), factory.models.map { it.texts })
        assertEquals(listOf(true, false), factory.models.map { it.closed })
    }

    @Test
    fun `given a model that refuses every text when a long one is embedded then the failure is thrown`() = runTest {
        val factory = FakeFactory(refuses = { true })

        failureOf { MediaPipeTextEmbeddingEngine(factory).generateEmbedding("a".repeat(MAX_TEXT_CHARS)) }

        assertEquals(listOf(true, true), factory.models.map { it.closed })
    }

    @Test
    fun `given the caller is cancelled while the model loads when another text comes then the loaded one is used`() =
        runTest {
            // Given
            val factory = FakeFactory()
            var caller: Job? = null
            var loads = 0
            val engine = MediaPipeTextEmbeddingEngine(
                object : TextEmbedderFactory {
                    override fun create(): LoadedTextEmbedder {
                        loads++
                        caller?.cancel()
                        return factory.create()
                    }
                },
            )

            // When
            caller = launch(start = CoroutineStart.LAZY) { engine.generateEmbedding("first") }
            caller.join()
            engine.generateEmbedding("second")

            // Then
            assertTrue(caller.isCancelled)
            assertEquals(1, loads)
            assertEquals(listOf("second"), factory.models.single().texts)
        }

    private suspend fun failureOf(block: suspend () -> Unit): RuntimeException {
        try {
            block()
        } catch (e: RuntimeException) {
            return e
        }
        fail("expected a failure")
        throw AssertionError()
    }
}
