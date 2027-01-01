package app.knotwork.android.data.engine

import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.streaming.StreamFrame
import app.knotwork.android.data.engine.retry.CloudRetryWrapper
import app.knotwork.android.data.network.FakeLocalNetworkAccess
import app.knotwork.android.domain.models.CloudProvider
import app.knotwork.android.domain.repositories.ApiKeyRepository
import app.knotwork.android.domain.repositories.NetworkSettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress

/**
 * A server the user runs at an IPv6 address, reached on the wire through the production
 * [KoogClientFactory]: the address is typed as a bracketed literal, judged by [ModelNetworkGate]
 * and by the transport's per-hop rule, and then has to be the address the client connects to.
 *
 * The server listens on the IPv6 loopback only, so an answer proves the request went to `::1`
 * and not to an IPv4 address the literal was mistaken for. Loopback stands in for the unique
 * local and Yggdrasil ranges: the rule reads all three through one function, and no test host
 * has an address in the other two.
 */
class Ipv6LoopbackServerEndToEndTest {

    private val server = MockWebServer().apply { start(InetAddress.getByName("::1"), 0) }

    @After
    fun tearDown() {
        server.close()
    }

    private val origin get() = "http://[::1]:${server.port}"

    private val apiKeys = mockk<ApiKeyRepository> {
        every { getBaseUrl(CloudProvider.OPENAI_COMPATIBLE) } answers { flowOf("$origin/v1") }
        every { getApiKey(CloudProvider.OPENAI_COMPATIBLE) } returns flowOf(null)
        every { getModel(CloudProvider.OPENAI_COMPATIBLE) } returns flowOf("qwen2.5-7b-instruct")
    }

    private fun networkSettings(approved: Set<String>, localOnly: Boolean) = mockk<NetworkSettings>(relaxed = true) {
        every { blockNetworkFromLocalModel } returns MutableStateFlow(localOnly)
        every { approvedCleartextOrigins } returns flowOf(approved)
        every { cloudRetryMaxAttempts } returns flowOf(1)
    }

    private suspend fun client(settings: NetworkSettings): LLMClient? =
        KoogClientFactory(apiKeys, ModelNetworkGate(settings), CloudRetryWrapper(settings), FakeLocalNetworkAccess())
            .createClient(CloudProvider.OPENAI_COMPATIBLE) as LLMClient?

    private fun streamed(content: String): MockResponse = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "text/event-stream")
        .body(
            "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\"," +
                "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"$content\"}," +
                "\"finish_reason\":null}]}\n\n" +
                "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\"," +
                "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: [DONE]\n\n",
        )
        .build()

    @Test
    fun `given an approved IPv6 address and the restriction on when chatting then the server answers`() = runBlocking {
        server.enqueue(streamed("hi"))
        val client = client(networkSettings(approved = setOf(origin), localOnly = true))!!
        val model = KoogCloudLlmModelResolver(apiKeys, KoogCloudModelCatalog())
            .resolveModel(CloudProvider.OPENAI_COMPATIBLE) as LLModel

        val text = client.executeStreaming(prompt("e2e") { user("hello") }, model).toList()
            .filterIsInstance<StreamFrame.TextDelta>().joinToString("") { it.text }

        assertEquals("hi", text)
        assertEquals("/v1/chat/completions", server.takeRequest().target)
    }

    @Test
    fun `given an IPv6 address nobody approved when a client is asked for then there is none`() = runBlocking {
        assertNull(client(networkSettings(approved = emptySet(), localOnly = false)))
        assertEquals(0, server.requestCount)
    }
}
