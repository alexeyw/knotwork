package app.knotwork.android.data.engine

import app.knotwork.android.domain.engine.TextEmbeddingEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * [TextEmbeddingEngine] over the bundled multilingual sentence encoder.
 *
 * Loads the model on the first text and keeps it. Two properties of MediaPipe's Text Embedder shape
 * this class:
 * - **It refuses a text longer than the model's input**, 2 048 tokens. A text is therefore embedded
 *   by its first [MAX_TEXT_CHARS] characters; whoever stores the text stores all of it. That much
 *   can still be too long, because a few rare characters expand when the tokenizer normalises them.
 *   Such a text is embedded by its first [SAFE_TEXT_CHARS] characters: were it to fail instead, a
 *   pass that recomputes many memories would stop at it every time.
 * - **A failure breaks it for good**: after one text it could not embed, it fails for every later
 *   one. So after any failure the model is dropped and loaded again.
 *
 * Not safe for concurrent use; [app.knotwork.android.data.services.embedding.MuseEmbeddingProvider]
 * runs one call at a time.
 *
 * @property embedderFactory Loads the model.
 */
class MediaPipeTextEmbeddingEngine @Inject constructor(private val embedderFactory: TextEmbedderFactory) :
    TextEmbeddingEngine {

    private var embedder: LoadedTextEmbedder? = null

    /**
     * Generates the embedding of [text], loading the model if it is not loaded.
     *
     * @param text The text to embed; only its beginning is read.
     * @return The vector of the text.
     * @throws RuntimeException When the model could not be loaded or could not embed the text.
     */
    override suspend fun generateEmbedding(text: String): FloatArray {
        val beginning = text.beginning(MAX_TEXT_CHARS)
        // Outside the try: a model that does not load says nothing about the text.
        val loaded = load()
        return try {
            embed(loaded, beginning)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            if (beginning.length <= SAFE_TEXT_CHARS) throw e
            Timber.w(e, "A text of %d characters was refused; embedding its beginning", beginning.length)
            embed(load(), beginning.beginning(SAFE_TEXT_CHARS))
        }
    }

    // Kept inside the block: a caller cancelled while the model loads must not lose it unclosed.
    private suspend fun load(): LoadedTextEmbedder =
        embedder ?: withContext(Dispatchers.IO) { embedderFactory.create().also { embedder = it } }

    private suspend fun embed(loaded: LoadedTextEmbedder, text: String): FloatArray = withContext(Dispatchers.Default) {
        try {
            loaded.embed(text)
        } catch (e: RuntimeException) {
            embedder = null
            release(loaded)
            throw e
        }
    }

    /** The first [limit] characters, or one fewer where the limit falls inside a surrogate pair. */
    private fun String.beginning(limit: Int): String = when {
        length <= limit -> this
        this[limit - 1].isHighSurrogate() -> substring(0, limit - 1)
        else -> substring(0, limit)
    }

    /** Closes a broken embedder. Closing it can fail as well, and must not hide the first failure. */
    private fun release(broken: LoadedTextEmbedder) {
        try {
            broken.close()
        } catch (e: RuntimeException) {
            Timber.w(e, "Closing a failed text embedder failed")
        }
    }

    internal companion object {
        /**
         * How much of a text is embedded. The model takes 2 048 tokens, two of which mark the
         * beginning and the end, and a token is at least one character of ordinary text.
         */
        const val MAX_TEXT_CHARS = 2_000

        /**
         * How much of any text fits, whatever its characters: normalisation (NFKC) turns one
         * character into 18 at most.
         */
        const val SAFE_TEXT_CHARS = 100
    }
}
