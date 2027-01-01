package app.knotwork.android.data.services.embedding

import app.knotwork.android.domain.engine.TextEmbeddingEngine
import app.knotwork.android.domain.services.EmbeddingProvider
import app.knotwork.android.domain.services.EmbeddingSimilarityScale
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * On-device [EmbeddingProvider] backed by the bundled Universal Sentence
 * Encoder Multilingual (`multilingual_sentence_encoder.task`, 512-d).
 *
 * This is the default provider: it runs fully on-device, needs no network and
 * no API key, and keeps user text private. Its vectors place a fact and its
 * translation close to each other, so a question finds facts written in
 * another language. It delegates the actual inference to [TextEmbeddingEngine]
 * so there is a single MediaPipe integration point; this class only adds the
 * richer [EmbeddingProvider] contract (id / displayName / dimension / batch)
 * on top.
 *
 * Calls are serialized with a [Mutex] because the engine holds a single native
 * handle that is not safe for concurrent `embed` calls.
 *
 * @property engine The MediaPipe-backed embedding engine.
 */
@Singleton
class MuseEmbeddingProvider @Inject constructor(private val engine: TextEmbeddingEngine) : EmbeddingProvider {

    private val mutex = Mutex()

    override val id: String = EmbeddingProvider.ID_MUSE

    override val displayName: String = "On-device (multilingual)"

    override val dimension: Int = DIMENSION

    override val similarityScale: EmbeddingSimilarityScale = EmbeddingSimilarityScale.MULTILINGUAL_SENTENCE_ENCODER

    /** The on-device model is always available — no credentials, no network. */
    override suspend fun isAvailable(): Boolean = true

    override suspend fun embed(text: String): FloatArray = mutex.withLock { engine.generateEmbedding(text) }

    /**
     * Embeds [texts] sequentially under a single lock acquisition.
     *
     * MediaPipe has no native batch API, so this maps over the single-text
     * path. Holding the lock across the whole batch avoids interleaving with
     * concurrent single embeds and amortizes lock overhead.
     */
    override suspend fun embed(texts: List<String>): List<FloatArray> {
        if (texts.isEmpty()) return emptyList()
        return mutex.withLock { texts.map { engine.generateEmbedding(it) } }
    }

    private companion object {
        /** Output dimension of the bundled model. */
        const val DIMENSION = 512
    }
}
