package app.knotwork.android.domain.engine

import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.streaming.IncompleteStreamException
import app.knotwork.android.domain.models.CloudProvider

/**
 * Whether a cloud answer that streamed to its end was whole, and if not, why.
 *
 * A stream ends normally in three cases that are not a whole answer. A provider whose connection
 * dies mid-answer does not always raise: the OpenAI-compatible clients end the stream and simply
 * omit the finish reason. Measured on a stub that cut the socket mid-stream: identical frames in
 * both cases apart from `End.finishReason` (`null` when cut, `"stop"` when complete). A provider
 * that stops the answer at a length limit, or declines it, or breaks it off, ends the stream with
 * a finish reason that says so. Every caller that turns a cloud stream into an answer — a Cloud
 * node, a structured step on a cloud model, a delegated task — asks this one rule, so they cannot
 * disagree.
 */
object CloudStreamEnd {

    /**
     * How the answer of [provider] with [model] ended.
     *
     * The reasons are matched by their text, whichever provider sent it: an OpenAI-compatible
     * server or an aggregator may pass on the reason of the model behind it, and no two providers
     * use one word for two things.
     *
     * @param provider The provider that answered.
     * @param model The model it answered with.
     * @param finishReason The end frame's finish reason, or `null` when it had none or never came.
     * @return How the answer ended. A stream without a reason is [CloudAnswerEnd.CutOff] only where
     *   that was measured to mean a cut ([reportsFinishReason]); elsewhere it says nothing and the
     *   answer counts as whole, as it does for an empty reason.
     */
    fun of(provider: CloudProvider, model: LLModel, finishReason: String?): CloudAnswerEnd {
        if (finishReason == null) {
            return if (reportsFinishReason(provider, model)) CloudAnswerEnd.CutOff else CloudAnswerEnd.Whole
        }
        return when (finishReason.lowercase()) {
            "", in WHOLE_REASONS -> CloudAnswerEnd.Whole
            in LENGTH_REASONS -> CloudAnswerEnd.LengthLimit(finishReason)
            in REFUSAL_REASONS -> CloudAnswerEnd.Refused(finishReason)
            in INTERRUPTION_REASONS -> CloudAnswerEnd.Interrupted(finishReason)
            else -> CloudAnswerEnd.Unrecognised(finishReason.take(MAX_SHOWN_REASON_CHARS))
        }
    }

    /**
     * Whether [error] is a client's own report that a stream stopped before its end. The clients of
     * Anthropic and Google, and OpenAI's for a model that streams through the Responses API, raise
     * it instead of ending the stream. An answer a Responses model stopped at its length limit
     * arrives here as well: Koog does not pass on the event that says so.
     *
     * @param error What the stream failed with.
     * @return `true` when the caller should report [CloudAnswerEnd.CutOff].
     */
    fun isCutOff(error: Throwable): Boolean = error is IncompleteStreamException

    /**
     * What a caller says when an answer that ended as [end] must not be used at all.
     *
     * @param providerId The wire id of the provider that answered.
     * @param end How the answer ended.
     * @return One or two sentences naming the provider and its reason, or `null` when the text may
     *   be used: it is whole, its reason is unknown, or it reached a length limit — what that one is
     *   worth is the caller's decision (see [lengthLimitMessage]).
     */
    fun rejectionOf(providerId: String, end: CloudAnswerEnd): String? = when (end) {
        CloudAnswerEnd.Whole, is CloudAnswerEnd.Unrecognised, is CloudAnswerEnd.LengthLimit -> null
        CloudAnswerEnd.CutOff -> truncatedMessage(providerId)
        is CloudAnswerEnd.Refused ->
            "'$providerId' did not complete the answer: the model declined the request or a content " +
                "filter stopped it (${end.reason}). The partial answer was discarded."
        is CloudAnswerEnd.Interrupted ->
            "'$providerId' broke the answer off on its side (${end.reason}). The partial answer was " +
                "discarded; try again."
    }

    /**
     * What a caller says when it needed a complete answer and the answer reached a length limit.
     *
     * @param providerId The wire id of the provider that answered.
     * @param end The limit it reached.
     * @return One sentence naming the provider and its reason.
     */
    fun lengthLimitMessage(providerId: String, end: CloudAnswerEnd.LengthLimit): String =
        "The answer from '$providerId' reached its length limit before it was complete (${end.reason}). " +
            "A model's thinking counts towards the limit too."

    /**
     * Whether an absent finish reason is evidence of a truncated answer for [provider]
     * answering with [model].
     *
     * Only true where it was actually measured against a stub, because the inverse
     * mistake — treating a healthy stream as truncated — fails working runs:
     *
     * - `DEEPSEEK` / `OPENAI` — **checked**. Measured on DeepSeek: a socket cut mid-stream
     *   ends the flow with `End(finishReason = null)` and no exception, while a complete
     *   stream ends with `End(finishReason = "stop")`. OpenAI shares the same streaming
     *   implementation (`AbstractOpenAILLMClient`), so the signal is the same one —
     *   **except for a model Koog streams through the Responses API** (see
     *   [streamsThroughResponsesApi]). That path ends every healthy answer with
     *   `End(finishReason = null)`, because a Responses stream carries a status rather
     *   than a finish reason, and Koog itself fails a stream that stops before its
     *   completion event (`requireEndFrame`). Checking there rejected every answer of the
     *   Codex and Pro models as cut off; measured against MockWebServer.
     * - `GOOGLE` — **checked**, and already correct without help: its client throws
     *   `IncompleteStreamException` on a cut (see [isCutOff]), so the check never fires for it.
     * - `ANTHROPIC` — **not needed**: its client throws on a cut too, measured against
     *   MockWebServer, so an absent reason is not how a cut answer shows itself.
     * - `OLLAMA` — **excluded**. Its client never emits a finish reason at all, so absence
     *   carries no information; enabling the check would fail every healthy Ollama run.
     * - `OPENROUTER` / `GROQ` / `OPENAI_COMPATIBLE` — **excluded pending measurement**. The
     *   stream parser is OpenAI's, but the signal is the server's: a server that omits the
     *   finish reason would have every healthy answer discarded as cut off.
     *
     * @param provider The provider that answers.
     * @param model The model it answers with.
     * @return `true` when a missing finish reason means the answer was cut off.
     */
    fun reportsFinishReason(provider: CloudProvider, model: LLModel): Boolean = when (provider) {
        CloudProvider.OPENAI -> !model.streamsThroughResponsesApi()
        CloudProvider.DEEPSEEK, CloudProvider.GOOGLE -> true
        CloudProvider.ANTHROPIC, CloudProvider.OLLAMA -> false
        // Same client as OpenAI, but whether each *server* sends the finish reason is what
        // matters, and none has been measured yet; off until the device check says otherwise.
        CloudProvider.OPENROUTER, CloudProvider.GROQ, CloudProvider.OPENAI_COMPATIBLE -> false
    }

    /**
     * What a caller says when it rejects a cut-off answer.
     *
     * @param providerId The wire id of the provider that stopped sending.
     * @return One sentence naming the provider and saying the partial answer was discarded.
     */
    fun truncatedMessage(providerId: String): String =
        "The response from '$providerId' was cut off before it finished — the connection " +
            "ended without a completion signal. The partial answer was discarded; try again."

    /**
     * Whether Koog's OpenAI client sends this model through the Responses API rather than
     * Chat Completions: it prefers Chat Completions whenever the model supports it, and
     * falls back to Responses only for a model that supports nothing else
     * (`OpenAILLMClient.determineParams`). `OpenAiResponsesStreamEndToEndTest` holds this
     * in step with the client, for every OpenAI model the app offers.
     *
     * @receiver The model about to be called.
     * @return `true` for a Responses-only model, such as the Codex and Pro lines.
     */
    private fun LLModel.streamsThroughResponsesApi(): Boolean =
        !supports(LLMCapability.OpenAIEndpoint.Completions) && supports(LLMCapability.OpenAIEndpoint.Responses)

    /** An unknown reason is the server's own text; this much of it is shown. */
    private const val MAX_SHOWN_REASON_CHARS = 64

    // The values the providers document for an answer's end, in lower case (read 31 December 2026).

    /** OpenAI, DeepSeek, OpenRouter and Google `stop`; Anthropic `end_turn` and `stop_sequence`. */
    private val WHOLE_REASONS = setOf("stop", "end_turn", "stop_sequence")

    /** OpenAI, DeepSeek, OpenRouter; Anthropic (two); Google (two). */
    private val LENGTH_REASONS =
        setOf("length", "max_tokens", "model_context_window_exceeded", "continuation")

    /** OpenAI, DeepSeek, OpenRouter; Anthropic; the rest are Google's. */
    private val REFUSAL_REASONS = setOf(
        "content_filter",
        "refusal",
        "safety",
        "recitation",
        "blocklist",
        "prohibited_content",
        "spii",
        "language",
        "escalation",
        "pup_limited_disabled",
    )

    /** DeepSeek (two); OpenRouter; the rest are Google's. */
    private val INTERRUPTION_REASONS = setOf(
        "insufficient_system_resource",
        "aborted",
        "error",
        "other",
        "malformed_response",
        "malformed_function_call",
        "unexpected_tool_call",
        "too_many_tool_calls",
        "missing_thought_signature",
    )
}

/**
 * A cloud answer that arrived but must not be used: it was cut off, declined, broken off, or reached
 * a length limit where a complete answer was needed. Thrown where the answer is returned rather than
 * emitted, so the caller's error path shows it as it shows any provider failure.
 *
 * @param reason What to tell the user, from [CloudStreamEnd].
 */
class CloudAnswerRejectedException(reason: String) : Exception(reason)
