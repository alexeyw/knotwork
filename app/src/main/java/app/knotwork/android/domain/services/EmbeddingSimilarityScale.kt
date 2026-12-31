package app.knotwork.android.domain.services

/**
 * What a cosine similarity means in the vector space of one [EmbeddingProvider].
 *
 * Embedders spread their scores differently: on one, two unrelated facts score 0.9, on
 * another two wordings of the same fact score 0.6. A threshold is therefore a property of
 * the embedder and not of the stage that applies it, so each provider states its own scale
 * ([EmbeddingProvider.similarityScale]) and every stage of the long-term memory reads the
 * scale of the provider whose vectors it compares.
 *
 * The values are fixed rather than user-tunable: they are measured on labelled pairs of
 * facts, which a user does not have.
 *
 * @property supersedeCandidate Similarity at or above which a stored fact is a candidate for
 *   being the same fact as a new one, or for being replaced by it. It only finds the
 *   candidate: [MemorySupersedeJudge] then reads the two texts, so a value that also admits
 *   different facts costs a model call and loses nothing.
 * @property sameFact Similarity at or above which two facts are taken for one **without**
 *   reading them: a second wording inside one extraction pass is skipped, and the re-ranker
 *   ([MemoryReranker]) returns only one of them. Nothing checks the decision, so it is never
 *   laxer than [supersedeCandidate].
 * @property indistinguishable Similarity at or above which the embedder cannot tell two
 *   members of a compaction cluster apart. A summary close to one is then just as close to
 *   the other, so [CompactionCoverageVerifier] lets it replace neither.
 */
data class EmbeddingSimilarityScale(val supersedeCandidate: Float, val sameFact: Float, val indistinguishable: Float) {

    init {
        require(listOf(supersedeCandidate, sameFact, indistinguishable).all { it > 0f && it <= 1f }) {
            "A similarity threshold must be above 0 and at most 1: $this"
        }
        require(sameFact >= supersedeCandidate) {
            "Facts merged without reading them must be at least as close as those a judge reads: $this"
        }
    }

    /** The scales the app ships. */
    companion object {

        /**
         * The scale of the bundled Universal Sentence Encoder.
         *
         * Measured on its recorded vectors (`supersede_pairs.json`). `0.92` finds all 14
         * rewordings and 14 of the 15 corrections, and with them 8 of the 12 different facts of
         * the same shape and 3 of the 6 unrelated ones. `0.98`: every pair of the fixture's
         * Russian facts sits at 0.990 or above, unrelated English facts at 0.961 or below, and
         * the English pairs at 0.98 or above (10 of 1 128) are all rewordings, corrections or
         * facts of the same shape.
         *
         * The OpenAI and Ollama providers use it too, as they always have. It was **not**
         * measured on their vectors.
         */
        val UNIVERSAL_SENTENCE_ENCODER: EmbeddingSimilarityScale = EmbeddingSimilarityScale(
            supersedeCandidate = 0.92f,
            sameFact = 0.92f,
            indistinguishable = 0.98f,
        )
    }
}
