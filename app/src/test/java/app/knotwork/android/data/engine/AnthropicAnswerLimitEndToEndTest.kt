package app.knotwork.android.data.engine

import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.clients.anthropic.AnthropicCacheControl
import ai.koog.prompt.executor.clients.anthropic.AnthropicParams
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.streaming.StreamFrame
import app.knotwork.android.domain.models.CloudProvider
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * How long an answer the app lets Claude write, read off the request on the wire: the client the
 * production [KoogClientFactory] builds, against a local server.
 *
 * Anthropic's API has no default — every request names `max_tokens` — and Koog's client fills in
 * 2048 when the caller names none. The app named none, so every Claude answer stopped at 2048
 * tokens, the model's thinking included, and the stop reason (`max_tokens`) made it look like an
 * answer that had ended.
 */
class AnthropicAnswerLimitEndToEndTest {

    private val requests = CopyOnWriteArrayList<JSONObject>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(checkNotNull(request.body) { "a request without a body" }.utf8())
                requests += body
                return if (body.optBoolean("stream")) streamedAnswer() else wholeAnswer()
            }
        }
        start()
    }

    private val model: LLModel = checkNotNull(KoogModelMapper.defaultModel(CloudProvider.ANTHROPIC))

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `given each Claude model the app offers when it is asked then it may answer up to its own limit`() {
        val models = checkNotNull(KoogModelMapper.offeredModels(CloudProvider.ANTHROPIC))

        models.forEach { model -> assertEquals(ANSWER, stream(QUESTION, model)) }

        assertEquals(
            models.map { "${it.id}: ${it.maxOutputTokens}" },
            models.zip(requests) { model, request -> "${model.id}: ${request.getInt(MAX_TOKENS)}" },
        )
        // Not vacuous: a model without a limit of its own would fall back to Koog's 2048.
        assertTrue("limits: ${models.map { it.maxOutputTokens }}", models.all { (it.maxOutputTokens ?: 0) >= 64_000 })
    }

    @Test
    fun `given a request that is not streamed when it is sent then it carries the limit of the model too`() {
        withClient { it.execute(QUESTION, model) }

        assertEquals(model.maxOutputTokens, requests.single().getLong(MAX_TOKENS))
    }

    @Test
    fun `given a caller that names a limit when it asks then its limit is sent`() {
        val question = QUESTION.withParams(QUESTION.params.copy(maxTokens = 7))

        stream(question, model)

        assertEquals(7, requests.single().getInt(MAX_TOKENS))
    }

    @Test
    fun `given parameters only Claude has when the limit is added then they are still sent`() {
        val question = QUESTION.withParams(AnthropicParams(topK = 5, cacheControl = AnthropicCacheControl.Default))

        stream(question, model)

        val request = requests.single()
        assertEquals(model.maxOutputTokens, request.getLong(MAX_TOKENS))
        assertEquals(5, request.getInt("top_k"))
        assertTrue("the cache request was dropped: $request", request.has("cache_control"))
    }

    /** The text [model] answers [question] with, streamed as every caller of the app asks for it. */
    private fun stream(question: Prompt, model: LLModel): String = withClient { client ->
        client.executeStreaming(question, model).toList()
            .filterIsInstance<StreamFrame.TextDelta>().joinToString("") { it.text }
    }

    /** Runs [block] on a client built as a run's is, with every request sent to the local server. */
    private fun <T> withClient(block: suspend (LLMClient) -> T): T = runBlocking {
        withTimeout(DEADLINE) {
            LocalServerClients.client(CloudProvider.ANTHROPIC, server).use { block(it) }
        }
    }

    private companion object {
        const val MAX_TOKENS = "max_tokens"
        const val ANSWER = "Hello"
        val DEADLINE = 30.seconds
        val QUESTION: Prompt = prompt("default") { user("Q") }

        fun wholeAnswer(): MockResponse = MockResponse.Builder()
            .code(200)
            .addHeader("Content-Type", "application/json")
            .body(
                """{"id":"msg_1","type":"message","role":"assistant","model":"m",""" +
                    """"content":[{"type":"text","text":"$ANSWER"}],"stop_reason":"end_turn",""" +
                    """"usage":{"input_tokens":1,"output_tokens":1}}""",
            )
            .build()

        fun streamedAnswer(): MockResponse = MockResponse.Builder()
            .code(200)
            .addHeader("Content-Type", "text/event-stream")
            .body(
                listOf(
                    """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                    """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$ANSWER"}}""",
                    """{"type":"content_block_stop","index":0}""",
                    """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
                    """{"type":"message_stop"}""",
                ).joinToString("") { "data: $it\n\n" },
            )
            .build()
    }
}
