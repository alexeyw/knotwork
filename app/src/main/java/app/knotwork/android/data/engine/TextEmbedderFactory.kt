package app.knotwork.android.data.engine

import android.content.Context
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.text.textembedder.TextEmbedder
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * The bundled embedding model, loaded and ready to turn text into vectors.
 *
 * Exists so that what [MediaPipeTextEmbeddingEngine] does around the model can be tested on the
 * JVM: MediaPipe's own `TextEmbedder` loads native code as soon as the class is touched.
 */
interface LoadedTextEmbedder : AutoCloseable {

    /**
     * Computes the vector of [text].
     *
     * @param text The text, no longer than the model takes.
     * @return The vector the model produced.
     * @throws RuntimeException When the model could not embed the text. MediaPipe's graph is broken
     *   from then on: every later call fails too, whatever its text.
     */
    fun embed(text: String): FloatArray
}

/**
 * Loads the bundled embedding model.
 */
interface TextEmbedderFactory {

    /**
     * Loads the model. Slow (hundreds of milliseconds) and blocking.
     *
     * @return A new embedder, which the caller closes.
     */
    fun create(): LoadedTextEmbedder
}

/**
 * Default implementation of [TextEmbedderFactory]: MediaPipe's Text Embedder over the model in the
 * app's assets.
 *
 * @property context Gives MediaPipe access to the assets.
 */
class DefaultTextEmbedderFactory @Inject constructor(@ApplicationContext private val context: Context) :
    TextEmbedderFactory {

    override fun create(): LoadedTextEmbedder {
        val options = TextEmbedder.TextEmbedderOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL_ASSET).build())
            .build()
        return MediaPipeTextEmbedder(TextEmbedder.createFromOptions(context, options))
    }

    private class MediaPipeTextEmbedder(private val embedder: TextEmbedder) : LoadedTextEmbedder {

        override fun embed(text: String): FloatArray =
            embedder.embed(text).embeddingResult().embeddings().first().floatEmbedding()

        override fun close() = embedder.close()
    }

    private companion object {
        /**
         * Universal Sentence Encoder Multilingual, made by
         * `config/memory-model/build_multilingual_encoder.py`.
         */
        const val MODEL_ASSET = "multilingual_sentence_encoder.task"
    }
}
