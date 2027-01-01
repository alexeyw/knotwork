package app.knotwork.android.domain.engine

/**
 * How a cloud answer that streamed to its end came to end, read from the provider's finish reason
 * by [CloudStreamEnd.of]. It decides what a caller may do with the text that arrived.
 */
sealed interface CloudAnswerEnd {

    /** The model ended the answer itself: the text is the whole answer. */
    data object Whole : CloudAnswerEnd

    /**
     * The provider gave a reason the app has no rule for. The text is used as it came — a server
     * the user runs may word a healthy end in its own way — and the reason is told.
     *
     * @property reason The reason as the provider sent it.
     */
    data class Unrecognised(val reason: String) : CloudAnswerEnd

    /**
     * The answer reached a length limit — the model's own, or its context window. What arrived is
     * the beginning of the answer: a person can read it, a step that needs a complete answer cannot
     * use it.
     *
     * @property reason The reason as the provider sent it.
     */
    data class LengthLimit(val reason: String) : CloudAnswerEnd

    /**
     * The model declined to answer, or the provider's content filter stopped it.
     *
     * @property reason The reason as the provider sent it.
     */
    data class Refused(val reason: String) : CloudAnswerEnd

    /**
     * The provider broke the answer off on its side: it ran out of resources, or the model
     * produced something it could not pass on.
     *
     * @property reason The reason as the provider sent it.
     */
    data class Interrupted(val reason: String) : CloudAnswerEnd

    /** The stream ended without the finish reason this provider always sends: the connection was cut. */
    data object CutOff : CloudAnswerEnd
}
