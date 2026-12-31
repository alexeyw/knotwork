package app.knotwork.android.data.engine

import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.streaming.StreamFrame
import app.knotwork.android.domain.models.CloudProvider
import kotlinx.coroutines.CancellationException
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
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * Every model the app offers, asked one question through the client a run uses: the request has to
 * leave under the id the user picked, and the answer has to arrive.
 *
 * An id in the list proves neither. Koog's Anthropic client sends only the models of its own
 * id table and refuses any other before a request is made, so a Claude model Koog does not name
 * would have stood in the list and failed every run.
 */
class OfferedCloudModelsEndToEndTest {

    private val askedFor = CopyOnWriteArrayList<String>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val body = JSONObject(checkNotNull(request.body) { "a request without a body" }.utf8())
                // Google names the model in the path, the others in the body.
                askedFor += GOOGLE_PATH.matchEntire(path)?.groupValues?.get(1) ?: body.getString("model")
                return answerTo(path)
            }
        }
        start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `given each OpenAI model the app offers when it is asked then its own id is sent and it answers`() {
        assertEachIsAskedByItsId(CloudProvider.OPENAI)
    }

    @Test
    fun `given each Claude model the app offers when it is asked then its own id is sent and it answers`() {
        assertEachIsAskedByItsId(CloudProvider.ANTHROPIC)
    }

    @Test
    fun `given each Gemini model the app offers when it is asked then its own id is sent and it answers`() {
        assertEachIsAskedByItsId(CloudProvider.GOOGLE)
    }

    @Test
    fun `given each DeepSeek model the app offers when it is asked then its own id is sent and it answers`() {
        assertEachIsAskedByItsId(CloudProvider.DEEPSEEK)
    }

    private fun assertEachIsAskedByItsId(provider: CloudProvider) {
        val models = checkNotNull(KoogModelMapper.offeredModels(provider))

        val outcomes = LocalServerClients.client(provider, server).use { client -> models.map { outcome(client, it) } }

        assertEquals(models.map { "${SNAPSHOTS[it.id] ?: it.id}: $ANSWER" }, outcomes)
    }

    /** The id the server was asked for and the text that came back, or why nothing did. */
    private fun outcome(client: LLMClient, model: LLModel): String = try {
        val text = runBlocking {
            withTimeout(DEADLINE) { client.executeStreaming(prompt("default") { user("Q") }, model).toList() }
        }.filterIsInstance<StreamFrame.TextDelta>().joinToString("") { it.text }
        "${askedFor.last()}: $text"
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "${model.id} was not asked: ${e.message}"
    }

    private companion object {
        const val ANSWER = "Hello"
        val DEADLINE = 30.seconds

        /** Offered by an alias that Koog sends as the snapshot the alias stands for. */
        val SNAPSHOTS = mapOf("claude-haiku-4-5" to "claude-haiku-4-5-20251001")
        val GOOGLE_PATH = Regex("/v1beta/models/([^:/]+):streamGenerateContent")

        /** A whole streamed answer in the shape of the API that serves [path]. */
        fun answerTo(path: String): MockResponse {
            val events = when {
                GOOGLE_PATH.matches(path) -> listOf(
                    """{"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"$ANSWER"}]},""" +
                        """"finishReason":"STOP"}]}""",
                )
                path == "/v1/messages" -> listOf(
                    """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                    """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$ANSWER"}}""",
                    """{"type":"content_block_stop","index":0}""",
                    """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
                    """{"type":"message_stop"}""",
                )
                path == "/v1/responses" -> listOf(
                    """{"type":"response.output_text.delta","item_id":"msg_1","output_index":0,""" +
                        """"content_index":0,"delta":"$ANSWER","sequence_number":1}""",
                    """{"type":"response.completed","sequence_number":2,"response":{"id":"resp_1",""" +
                        """"object":"response","created_at":1,"model":"m","output":[],""" +
                        """"parallel_tool_calls":true,"status":"completed","text":{"format":{"type":"text"}}}}""",
                )
                path.endsWith("/chat/completions") -> listOf(
                    """{"id":"x","object":"chat.completion.chunk","created":1,"model":"m",""" +
                        """"system_fingerprint":"fp",""" +
                        """"choices":[{"index":0,"delta":{"role":"assistant","content":"$ANSWER"},""" +
                        """"finish_reason":"stop"}]}""",
                    "[DONE]",
                )
                else -> return MockResponse.Builder().code(404).body("no API at $path").build()
            }
            return MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/event-stream")
                .body(events.joinToString("") { "data: $it\n\n" })
                .build()
        }
    }
}
