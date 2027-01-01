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
 * All but the search threshold are fixed rather than user-tunable: they are measured on
 * labelled pairs of facts, which a user does not have.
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
 * @property searchDefault Similarity a stored fact has to reach to be found by a search, until
 *   the user sets another value: `MemorySettings.memorySearchThreshold` holds the user's.
 * @property searchRange The values the user can set for the search. Outside it the provider's
 *   search returns nearly everything or nearly nothing.
 */
data class EmbeddingSimilarityScale(
    val supersedeCandidate: Float,
    val sameFact: Float,
    val indistinguishable: Float,
    val searchDefault: Float,
    val searchRange: ClosedFloatingPointRange<Float>,
) {

    init {
        require(listOf(supersedeCandidate, sameFact, indistinguishable).all { it > 0f && it <= 1f }) {
            "A similarity threshold must be above 0 and at most 1: $this"
        }
        require(sameFact >= supersedeCandidate) {
            "Facts merged without reading them must be at least as close as those a judge reads: $this"
        }
        require(searchDefault in searchRange) { "The default of the search must be a value the user can set: $this" }
    }

    /** The scales the app ships. */
    companion object {

        /**
         * The scale of the bundled Universal Sentence Encoder Multilingual.
         *
         * Measured on its recorded vectors (`supersede_pairs.json`, facts in English, Russian and
         * Spanish). `supersedeCandidate` finds 15 of the 16 rewordings and all 17 corrections, and
         * with them 8 of the 14 different facts of the same shape and none of the 9 unrelated
         * ones. `sameFact`, which nothing checks, takes 6 rewordings and 2 corrections for one
         * fact, and none of the different ones.
         *
         * The other two were measured on facts and questions the repository does not carry.
         * `indistinguishable`: look-alikes such as a doctor's and a dentist's appointment on one
         * day sit at 0.82, and at 0.98 a summary that names one of them replaced the other as well.
         * `searchDefault` lets through 49 of 50 right answers and 76 of 450 wrong ones: a question
         * and an unrelated fact score around 0.03 on this model, a question and its answer can
         * score 0.1.
         */
        val MULTILINGUAL_SENTENCE_ENCODER: EmbeddingSimilarityScale = EmbeddingSimilarityScale(
            supersedeCandidate = 0.55f,
            sameFact = 0.85f,
            indistinguishable = 0.80f,
            searchDefault = 0.10f,
            searchRange = 0.05f..0.5f,
        )

        /**
         * What the OpenAI and Ollama providers have always used: the numbers set for the English
         * model the app shipped before [MULTILINGUAL_SENTENCE_ENCODER]. They were **not** measured
         * on the vectors of either provider.
         */
        val UNMEASURED: EmbeddingSimilarityScale = EmbeddingSimilarityScale(
            supersedeCandidate = 0.92f,
            sameFact = 0.92f,
            indistinguishable = 0.98f,
            searchDefault = 0.55f,
            searchRange = 0.3f..0.9f,
        )
    }
}
