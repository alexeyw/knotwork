package app.knotwork.android.data.engine

import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.clients.openai.OpenAIModels
import app.knotwork.android.data.tools.local.DelegateTaskTool
import app.knotwork.android.domain.engine.CloudLlmClientFactory
import app.knotwork.android.domain.engine.CloudLlmModelResolver
import app.knotwork.android.domain.engine.CloudStreamEnd
import app.knotwork.android.domain.engine.LengthLimitNotice
import app.knotwork.android.domain.engine.executors.CloudLlmNodeExecutor
import app.knotwork.android.domain.models.ChatMessage
import app.knotwork.android.domain.models.CloudProvider
import app.knotwork.android.domain.models.NodeModel
import app.knotwork.android.domain.models.NodeOutput
import app.knotwork.android.domain.models.NodeType
import app.knotwork.android.domain.models.Role
import app.knotwork.android.domain.repositories.ApiKeyRepository
import app.knotwork.android.domain.repositories.ChatRepository
import app.knotwork.android.domain.repositories.GenerationSettings
import app.knotwork.android.domain.services.EnglishChatSystemRows
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * What the app makes of the reason a provider gives for ending an answer, end to end: the clients
 * [KoogClientFactory] builds against a local server, and the three places that turn a cloud stream
 * into an answer — a Cloud node, a structured step and a delegated task.
 *
 * A provider that stops an answer at its length limit, declines it, or breaks it off on its side
 * ends the stream normally and says why in the last frame. The app looked only at whether a reason
 * was there, so a third of an answer, or the beginning of a refusal, was shown as the whole.
 */
class CloudAnswerEndEndToEndTest {

    /** The finish reason the server ends each answer with. */
    @Volatile
    private var reason = ""

    /** The text the server streams before it. */
    @Volatile
    private var text = ANSWER

    /** Whether the server closes the connection before it says the answer has ended. */
    @Volatile
    private var cut = false

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = answerTo(request.url.encodedPath)
        }
        start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `given a provider that ends an answer as whole when a Cloud node asks then it is delivered without a word`() {
        WHOLE.forEach { (provider, reason) ->
            val run = runNode(provider, reason)

            assertEquals("$provider $reason", ANSWER, run.answer)
            assertEquals("$provider $reason", emptyList<String>(), run.console)
            assertEquals("$provider $reason", emptyList<ChatMessage>(), run.chat)
        }
    }

    @Test
    fun `given an answer stopped at the length limit when a Cloud node asks then it is delivered and marked`() {
        LENGTH.forEach { (provider, reason) ->
            val run = runNode(provider, reason)

            assertEquals("$provider $reason", ANSWER, run.answer)
            assertTrue("$provider $reason: ${run.console}", run.console.single().contains("length limit ($reason)"))
            val row = run.chat.single()
            assertEquals(EnglishChatSystemRows.answerReachedLengthLimit(provider), row.content)
            assertEquals("the chat shows only final rows", Role.SYSTEM to true, row.role to row.isFinal)
        }
    }

    @Test
    fun `given the limit was reached before any text when a Cloud node asks then the node fails and says so`() {
        text = ""

        val run = runNode(CloudProvider.DEEPSEEK, "length")

        assertNull(run.answer)
        assertTrue("${run.error}", checkNotNull(run.error).contains("length limit"))
        assertEquals("there is no answer to warn about", emptyList<ChatMessage>(), run.chat)
    }

    @Test
    fun `given an answer the provider declined or broke off when a Cloud node asks then the node says why`() {
        (REFUSED + INTERRUPTED).forEach { (provider, reason) ->
            val run = runNode(provider, reason)

            assertNull("$provider $reason: the partial text became the answer", run.answer)
            assertTrue("$provider $reason: ${run.error}", run.error.orEmpty().contains("($reason)"))
            assertTrue("$provider $reason: ${run.error}", run.error.orEmpty().contains(provider.id))
            assertEquals("$provider $reason", emptyList<ChatMessage>(), run.chat)
        }
    }

    @Test
    fun `given a reason the app does not know when a Cloud node asks then the console names it`() {
        val run = runNode(CloudProvider.OPENAI_COMPATIBLE, "something_new")

        assertEquals(ANSWER, run.answer)
        assertTrue("${run.console}", run.console.single().contains("something_new"))
    }

    @Test
    fun `given a stream that stops before its end when a Cloud node asks then the answer is called cut off`() {
        cut = true

        CUT_IS_SEEN.forEach { (provider, modelId) ->
            val run = runNode(provider, reason = "", modelId)

            assertNull("$provider: the partial text became the answer", run.answer)
            assertTrue("$provider: ${run.error}", run.error.orEmpty().contains("was cut off before it finished"))
        }
    }

    @Test
    fun `given a Responses model at its length limit when a Cloud node asks then the answer is called cut off`() {
        // Koog does not pass on the event that says why, so the reason is lost; what reached the user
        // was Koog's own "Stream completed without receiving an End frame".
        val run = runNode(CloudProvider.OPENAI, "max_output_tokens", OpenAIModels.Chat.GPT5_3Codex.id)

        assertNull(run.answer)
        assertTrue("${run.error}", run.error.orEmpty().contains("was cut off before it finished"))
    }

    @Test
    fun `given Ollama at its length limit when a Cloud node asks then the answer passes unmarked`() {
        // A known limit: Koog's Ollama client drops `done_reason`. When this fails, it stopped
        // dropping it — map the value and correct the user guide.
        val run = runNode(CloudProvider.OLLAMA, "length")

        assertEquals("${run.error}", ANSWER, run.answer)
        assertEquals(emptyList<String>(), run.console)
    }

    @Test
    fun `given a structured step when the answer did not end as whole then the step fails with the reason`() {
        (LENGTH + REFUSED + INTERRUPTED).forEach { (provider, reason) ->
            val outcome = runStructured(provider, reason)

            assertNull("$provider $reason: the partial text was returned", outcome.answer)
            assertTrue("$provider $reason: ${outcome.error}", outcome.error.orEmpty().contains(provider.id))
        }
        WHOLE.forEach { (provider, reason) ->
            assertEquals("$provider $reason", ANSWER, runStructured(provider, reason).answer)
        }
    }

    @Test
    fun `given a delegated task when the answer stopped at the length limit then it is returned as partial`() {
        LENGTH.forEach { (provider, reason) ->
            val result = delegate(provider, reason)

            assertTrue("$provider $reason: $result", result.startsWith("Partial:"))
            assertTrue("$provider $reason: $result", result.endsWith(ANSWER))
        }
    }

    @Test
    fun `given a delegated task when the provider declined or broke off then it is an error without the text`() {
        (REFUSED + INTERRUPTED).forEach { (provider, reason) ->
            val result = delegate(provider, reason)

            assertTrue("$provider $reason: $result", result.startsWith("Error:") && result.contains("($reason)"))
            assertTrue("$provider $reason: $result", ANSWER !in result)
        }
        assertTrue(delegate(CloudProvider.OPENAI, "stop").startsWith("Success:"))
    }

    @Test
    fun `given a stream that stops before its end when another caller asks then it says cut off as the node does`() {
        // Some clients raise on a cut and some end the stream normally; the words are the same.
        cut = true
        listOf(CloudProvider.OPENAI, CloudProvider.DEEPSEEK, CloudProvider.ANTHROPIC, CloudProvider.GOOGLE).forEach {
            val structured = runStructured(it, "unused")
            val delegated = delegate(it, "unused")

            assertNull("$it: the partial text was returned", structured.answer)
            assertEquals("$it", CloudStreamEnd.truncatedMessage(it.id), structured.error)
            assertEquals("$it", "Error: ${CloudStreamEnd.truncatedMessage(it.id)}", delegated)
        }
    }

    /**
     * What a run of one caller left behind.
     *
     * @property answer The text handed on, or `null` when the caller failed.
     * @property error What the caller failed with.
     * @property console The console lines of a Cloud node.
     * @property chat The rows a Cloud node wrote into the chat.
     */
    private class Outcome(
        val answer: String?,
        val error: String?,
        val console: List<String> = emptyList(),
        val chat: List<ChatMessage> = emptyList(),
    )

    private fun runNode(provider: CloudProvider, reason: String, modelId: String? = null): Outcome =
        ask(provider, reason, modelId) { factory, resolver ->
            val settings = mockk<GenerationSettings> { every { systemPromptPrefix } returns flowOf("") }
            val chat = mutableListOf<ChatMessage>()
            val chatRepository = mockk<ChatRepository> { coEvery { saveMessage(capture(chat)) } returns Unit }
            val executor = CloudLlmNodeExecutor(
                settings,
                mockk(),
                mockk(relaxed = true),
                factory,
                resolver,
                mockk(relaxed = true),
                LengthLimitNotice(chatRepository, EnglishChatSystemRows),
            )
            val node = NodeModel("1", NodeType.CLOUD, 0f, 0f, cloudProvider = provider.id)
            val outputs = executor.execute(node, "input", "s1", "Q").toList()
            val result = outputs.filterIsInstance<NodeOutput.Result>().single().result
            val console = outputs.filterIsInstance<NodeOutput.Console>().map { it.message }
            Outcome(result.outputText, result.error, console, chat)
        }

    private fun runStructured(provider: CloudProvider, reason: String): Outcome =
        ask(provider, reason) { factory, resolver ->
            val client = checkNotNull(
                KoogStructuredInferenceClientFactory(factory, resolver, mockk(relaxed = true)).create(provider) { },
            )
            try {
                Outcome(client.infer("Q", temperature = null), error = null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Outcome(answer = null, error = e.message)
            }
        }

    private fun delegate(provider: CloudProvider, reason: String): String = ask(provider, reason) { factory, resolver ->
        DelegateTaskTool(factory, resolver, mockk(relaxed = true)).executeDelegation("Q", provider.id)
    }

    /**
     * Runs [block] on a client of its own for [provider], with the server ending each answer with
     * [reason] and [modelId] saved as the provider's model — or its default, where it has one.
     */
    private fun <T> ask(
        provider: CloudProvider,
        reason: String,
        modelId: String? = null,
        block: suspend (CloudLlmClientFactory, CloudLlmModelResolver) -> T,
    ): T {
        this.reason = reason
        return LocalServerClients.client(provider, server).use { client: LLMClient ->
            val factory = mockk<CloudLlmClientFactory> { coEvery { createClient(provider, any()) } returns client }
            val keys = mockk<ApiKeyRepository> {
                every { getModel(provider) } returns flowOf(modelId ?: "some-model".takeIf { provider.requiresModel })
                every { getOllamaContextWindowSize() } returns flowOf(4096)
            }
            val resolver = KoogCloudLlmModelResolver(keys, KoogCloudModelCatalog())
            runBlocking { withTimeout(DEADLINE) { block(factory, resolver) } }
        }
    }

    /** The streamed answer in the shape of the API that serves [path], ended with [reason] or [cut]. */
    private fun answerTo(path: String): MockResponse = when {
        path.contains(":streamGenerateContent") -> sse(
            googleChunk(text, finishReason = null),
            googleChunk("", reason).unlessCut(),
        )
        path == "/v1/messages" -> sse(
            """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$text"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"message_delta","delta":{"stop_reason":"$reason"},"usage":{"output_tokens":1}}""".unlessCut(),
            """{"type":"message_stop"}""".unlessCut(),
        )
        path == "/v1/responses" -> sse(
            """{"type":"response.output_text.delta","item_id":"msg_1","output_index":0,""" +
                """"content_index":0,"delta":"$text","sequence_number":1}""",
            (
                """{"type":"response.incomplete","sequence_number":2,"response":{"id":"resp_1",""" +
                    """"object":"response","created_at":1,"model":"m","output":[],"parallel_tool_calls":true,""" +
                    """"status":"incomplete","incomplete_details":{"reason":"$reason"},""" +
                    """"text":{"format":{"type":"text"}}}}"""
                ).unlessCut(),
        )
        path.endsWith("/chat/completions") -> sse(
            chatChunk("""{"role":"assistant","content":"$text"}""", finishReason = null),
            chatChunk("{}", reason).unlessCut(),
            "[DONE]".unlessCut(),
        )
        path == "/api/chat" -> MockResponse.Builder().code(200).addHeader("Content-Type", "application/x-ndjson").body(
            """{"model":"m","message":{"role":"assistant","content":"$text"},"done":false}""" + "\n" +
                """{"model":"m","message":{"role":"assistant","content":""},"done":true,"done_reason":"$reason"}""" +
                "\n",
        ).build()
        else -> MockResponse.Builder().code(404).body("no API at $path").build()
    }

    private fun String.unlessCut(): String? = takeUnless { cut }

    private companion object {
        const val ANSWER = "Hello world"
        val DEADLINE = 30.seconds

        /** Reasons of an answer that ended where the model ended it. */
        val WHOLE = listOf(
            CloudProvider.OPENAI to "stop",
            CloudProvider.DEEPSEEK to "stop",
            CloudProvider.OPENROUTER to "stop",
            CloudProvider.GROQ to "stop",
            CloudProvider.OPENAI_COMPATIBLE to "stop",
            CloudProvider.ANTHROPIC to "end_turn",
            CloudProvider.ANTHROPIC to "stop_sequence",
            CloudProvider.GOOGLE to "STOP",
        )

        /** Reasons of an answer stopped at a length limit. */
        val LENGTH = listOf(
            CloudProvider.OPENAI to "length",
            CloudProvider.DEEPSEEK to "length",
            CloudProvider.OPENROUTER to "length",
            CloudProvider.GROQ to "length",
            CloudProvider.OPENAI_COMPATIBLE to "length",
            CloudProvider.ANTHROPIC to "max_tokens",
            CloudProvider.ANTHROPIC to "model_context_window_exceeded",
            CloudProvider.GOOGLE to "MAX_TOKENS",
        )

        /** Reasons of an answer the model declined or a filter stopped. */
        val REFUSED = listOf(
            CloudProvider.OPENAI to "content_filter",
            CloudProvider.DEEPSEEK to "content_filter",
            CloudProvider.ANTHROPIC to "refusal",
            CloudProvider.GOOGLE to "SAFETY",
            CloudProvider.GOOGLE to "PROHIBITED_CONTENT",
        )

        /** Reasons of an answer the provider broke off on its side. */
        val INTERRUPTED = listOf(
            CloudProvider.DEEPSEEK to "insufficient_system_resource",
            CloudProvider.OPENROUTER to "error",
            CloudProvider.GOOGLE to "MALFORMED_RESPONSE",
            CloudProvider.GOOGLE to "OTHER",
        )

        /** The providers whose dropped connection the app can tell from an answer; `null` is the default model. */
        val CUT_IS_SEEN = listOf(
            CloudProvider.OPENAI to OpenAIModels.Chat.GPT5_4.id,
            CloudProvider.OPENAI to OpenAIModels.Chat.GPT5_3Codex.id,
            CloudProvider.DEEPSEEK to null,
            CloudProvider.ANTHROPIC to null,
            CloudProvider.GOOGLE to null,
        )

        fun chatChunk(delta: String, finishReason: String?): String =
            """{"id":"x","object":"chat.completion.chunk","created":1,"model":"m","system_fingerprint":"fp",""" +
                """"choices":[{"index":0,"delta":$delta,"finish_reason":${finishReason?.let { "\"$it\"" }}}]}"""

        fun googleChunk(text: String, finishReason: String?): String {
            val reason = finishReason?.let { ""","finishReason":"$it"""" }.orEmpty()
            return """{"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"$text"}]}$reason}]}"""
        }

        fun sse(vararg events: String?): MockResponse = MockResponse.Builder()
            .code(200)
            .addHeader("Content-Type", "text/event-stream")
            .body(events.filterNotNull().joinToString("") { "data: $it\n\n" })
            .build()
    }
}
