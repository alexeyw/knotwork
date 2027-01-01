package app.knotwork.android.domain.services

import kotlin.math.sqrt

/**
 * The single implementation of the vector metric used across the long-term
 * memory subsystem.
 *
 * Every stage of the memory lifecycle compares embeddings: the vector search
 * ranks stored chunks against the query, extraction rejects facts that restate
 * something already stored, the re-ranker collapses restatements that survived
 * into the retrieval pool, and compaction clusters chunks before summarising
 * them. Those stages must agree on what "similar" means — a stage using a
 * subtly different formula would accept as novel exactly what another stage
 * treats as a duplicate. Hence one object. What a given similarity *means* depends
 * on the embedder that made the vectors: see [EmbeddingSimilarityScale].
 */
object MemoryVectorSimilarity {

    /**
     * Computes the component-wise mean of [vectors] — the centroid of the group
     * they form in the embedding space.
     *
     * Used as the reference point a consolidation summary is judged against
     * (see [CompactionCoverageVerifier]): the centroid is, by construction, the
     * single vector closest to the group as a whole, so it is the natural
     * yardstick for "how central should a faithful summary of this group be".
     *
     * Vectors are averaged only when they share the dimensionality of the first
     * usable vector; differently-sized ones (chunks embedded by another
     * provider and awaiting the background re-embed) are skipped rather than
     * silently truncated or padded, both of which would corrupt the mean.
     *
     * @param vectors The group whose centroid is wanted.
     * @return The mean vector, or an empty array when [vectors] contains no
     *   usable vector at all. An empty result compares as `0f` through
     *   [cosine], so callers degrade to "cannot be judged" instead of throwing.
     */
    fun centroid(vectors: List<FloatArray>): FloatArray {
        val reference = vectors.firstOrNull { it.isNotEmpty() } ?: return FloatArray(0)
        val sum = FloatArray(reference.size)
        var counted = 0
        for (vector in vectors) {
            if (vector.size != reference.size) continue
            for (i in vector.indices) {
                sum[i] += vector[i]
            }
            counted++
        }
        for (i in sum.indices) {
            sum[i] /= counted
        }
        return sum
    }

    /**
     * Computes the cosine similarity of two embedding vectors.
     *
     * @param a First vector.
     * @param b Second vector.
     * @return Similarity in `-1f..1f`, or `0f` when the vectors cannot be
     *   meaningfully compared: differing dimensions (chunks embedded by
     *   different providers, e.g. one awaiting the background re-embed), an
     *   empty vector, or a zero-magnitude operand. Returning `0f` rather than
     *   throwing keeps a not-yet-repaired chunk merely unmatched instead of
     *   breaking the search that encounters it.
     */
    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0f
        var normA = 0f
        var normB = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        if (normA == 0f || normB == 0f) return 0f
        return dot / (sqrt(normA) * sqrt(normB))
    }
}
