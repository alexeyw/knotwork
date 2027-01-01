package app.knotwork.android.domain.engine

import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import app.knotwork.android.domain.models.CloudProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CloudStreamEnd]: what each finish reason says about an answer, which providers' missing reason
 * means a cut one — by measurement, per provider and, on OpenAI, per endpoint — and what the user is
 * told about an answer that must not be used. `CloudAnswerEndEndToEndTest` holds the same on the wire.
 */
class CloudStreamEndTest {

    @Test
    fun `given a stream without a finish reason when read then only the measured providers call it cut off`() {
        val cut = CloudProvider.entries.filter { CloudStreamEnd.of(it, CHAT_MODEL, null) == CloudAnswerEnd.CutOff }

        assertEquals(setOf(CloudProvider.OPENAI, CloudProvider.DEEPSEEK, CloudProvider.GOOGLE), cut.toSet())
        assertEquals(
            "the others say nothing, and the answer counts as whole",
            setOf(CloudAnswerEnd.Whole),
            (CloudProvider.entries - cut.toSet()).map { CloudStreamEnd.of(it, CHAT_MODEL, null) }.toSet(),
        )
    }

    @Test
    fun `given a Responses-only OpenAI model when its stream ends without a finish reason then it is not cut off`() {
        // A Responses stream ends every healthy answer without one; Koog fails a cut one itself.
        assertEquals(CloudAnswerEnd.Whole, CloudStreamEnd.of(CloudProvider.OPENAI, RESPONSES_ONLY_MODEL, null))
    }

    @Test
    fun `given each documented reason when read then it means the same from every provider and in either case`() {
        val meaning = mapOf<String, (String) -> CloudAnswerEnd>(
            "stop end_turn stop_sequence" to { CloudAnswerEnd.Whole },
            "length max_tokens model_context_window_exceeded continuation" to CloudAnswerEnd::LengthLimit,
            "content_filter refusal safety recitation blocklist prohibited_content spii language escalation " +
                "pup_limited_disabled" to CloudAnswerEnd::Refused,
            "insufficient_system_resource aborted error other malformed_response malformed_function_call " +
                "unexpected_tool_call too_many_tool_calls missing_thought_signature" to CloudAnswerEnd::Interrupted,
        )

        CloudProvider.entries.forEach { provider ->
            meaning.forEach { (reasons, end) ->
                reasons.split(" ").flatMap { listOf(it, it.uppercase()) }.forEach { reason ->
                    val read = CloudStreamEnd.of(provider, CHAT_MODEL, reason)
                    assertEquals("$provider $reason", end(reason), read)
                }
            }
        }
    }

    @Test
    fun `given a reason no provider documents when read then the answer may be used and the reason is kept short`() {
        val end = CloudStreamEnd.of(CloudProvider.OPENAI_COMPATIBLE, CHAT_MODEL, "x".repeat(500))

        assertEquals(CloudAnswerEnd.Unrecognised("x".repeat(64)), end)
        assertNull(CloudStreamEnd.rejectionOf("openai_compatible", end))
        assertEquals(
            "an empty reason says nothing",
            CloudAnswerEnd.Whole,
            CloudStreamEnd.of(CloudProvider.OPENAI_COMPATIBLE, CHAT_MODEL, ""),
        )
    }

    @Test
    fun `given an answer that must not be used when told then the message names the provider and its reason`() {
        assertEquals(
            "The response from 'deepseek' was cut off before it finished — the connection " +
                "ended without a completion signal. The partial answer was discarded; try again.",
            CloudStreamEnd.rejectionOf("deepseek", CloudAnswerEnd.CutOff),
        )
        assertEquals(
            "'google' did not complete the answer: the model declined the request or a content filter " +
                "stopped it (SAFETY). The partial answer was discarded.",
            CloudStreamEnd.rejectionOf("google", CloudAnswerEnd.Refused("SAFETY")),
        )
        assertEquals(
            "'openrouter' broke the answer off on its side (error). The partial answer was discarded; try again.",
            CloudStreamEnd.rejectionOf("openrouter", CloudAnswerEnd.Interrupted("error")),
        )
    }

    @Test
    fun `given an answer at its length limit when told then using it is left to the caller`() {
        val end = CloudAnswerEnd.LengthLimit("max_tokens")

        assertNull(CloudStreamEnd.rejectionOf("anthropic", end))
        assertEquals(
            "The answer from 'anthropic' reached its length limit before it was complete (max_tokens). " +
                "A model's thinking counts towards the limit too.",
            CloudStreamEnd.lengthLimitMessage("anthropic", end),
        )
        assertNull(CloudStreamEnd.rejectionOf("anthropic", CloudAnswerEnd.Whole))
    }

    @Test
    fun `given another failure with the same words when asked then it is not a cut stream`() {
        assertFalse(CloudStreamEnd.isCutOff(IllegalStateException("Stream completed without receiving an End frame")))
        assertTrue(CloudAnswerRejectedException("why").message == "why")
    }

    private companion object {
        /** A model that supports Chat Completions, as every model but the Responses-only lines does. */
        val CHAT_MODEL = LLModel(
            LLMProvider.OpenAI,
            "gpt-chat",
            listOf(LLMCapability.OpenAIEndpoint.Completions, LLMCapability.OpenAIEndpoint.Responses),
        )

        /** A model Koog can stream only through the Responses API, like the Codex and Pro lines. */
        val RESPONSES_ONLY_MODEL = LLModel(
            LLMProvider.OpenAI,
            "gpt-codex",
            listOf(LLMCapability.OpenAIEndpoint.Responses),
        )
    }
}
