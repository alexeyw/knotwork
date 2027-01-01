package app.knotwork.android.data.engine

import ai.koog.http.client.KoogHttpClient
import ai.koog.http.client.ktor.KtorKoogHttpClient
import app.knotwork.android.data.engine.retry.CloudRetryWrapper
import app.knotwork.android.data.network.FakeLocalNetworkAccess
import app.knotwork.android.domain.connection.AddressRefusal
import app.knotwork.android.domain.connection.ConnectionCheckResult
import app.knotwork.android.domain.connection.ConnectionFailure
import app.knotwork.android.domain.connection.ConnectionRefusal
import app.knotwork.android.domain.connection.ProviderConnectionDraft
import app.knotwork.android.domain.models.CloudProvider
import app.knotwork.android.domain.repositories.NetworkActivityTracker
import app.knotwork.android.domain.repositories.NetworkSettings
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.BindException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * [KoogProviderConnectionChecker] on the wire: the request each provider's check sends, what it
 * makes of the answer, and that a refused check sends nothing and tells the privacy indicator
 * nothing.
 *
 * Hosted providers have fixed addresses; their requests are routed to the local server behind the
 * real transport, so the per-hop rule and the deadlines still apply.
 */
class KoogProviderConnectionCheckerTest {

    private val server = MockWebServer().apply { start() }
    private val elsewhere = MockWebServer().apply { start() }

    @After
    fun tearDown() {
        server.close()
        elsewhere.close()
    }

    private val origin get() = server.url("/").toString().trimEnd('/')
    private val localOnly = MutableStateFlow(false)
    private val approved = MutableStateFlow(setOf<String>())

    private val networkSettings = mockk<NetworkSettings>(relaxed = true) {
        every { blockNetworkFromLocalModel } returns localOnly
        every { approvedCleartextOrigins } returns approved
        every { cloudRetryMaxAttempts } returns flowOf(1)
    }
    private val tracker = mockk<NetworkActivityTracker>(relaxed = true)
    private val localNetwork = FakeLocalNetworkAccess()

    private fun checker(routeHosted: Boolean = false): KoogProviderConnectionChecker {
        val gate = ModelNetworkGate(networkSettings)
        val factory = KoogClientFactory(mockk(), gate, CloudRetryWrapper(networkSettings), localNetwork)
        return KoogProviderConnectionChecker(factory, gate, tracker, localNetwork).apply {
            if (routeHosted) {
                transportFor = { retryAfter, rule ->
                    Rerouting(
                        KoogTransportFactory(KtorKoogHttpClient.Factory(), retryAfter, rule, localNetwork),
                        origin,
                    )
                }
            }
        }
    }

    /** Sends every client to [origin], keeping the path of the address it was built for. */
    private class Rerouting(private val delegate: KoogHttpClient.Factory, private val origin: String) :
        KoogHttpClient.Factory {
        override fun create(
            clientName: String,
            baseUrl: String,
            headers: Map<String, String>,
            queryParameters: Map<String, String>,
            requestTimeoutMillis: Long,
            connectTimeoutMillis: Long,
            socketTimeoutMillis: Long,
            json: Json,
        ): KoogHttpClient = delegate.create(
            clientName,
            origin + URI(baseUrl).rawPath.orEmpty(),
            headers,
            queryParameters,
            requestTimeoutMillis,
            connectTimeoutMillis,
            socketTimeoutMillis,
            json,
        )
    }

    /** A test body with a deadline: a check that waits on a server with nothing queued fails, not hangs. */
    private fun bounded(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(30.seconds, block) }

    /** The next request the server received; fails instead of waiting for one that never comes. */
    private fun MockWebServer.taken(): RecordedRequest =
        checkNotNull(takeRequest(5, TimeUnit.SECONDS)) { "the server received no further request" }

    /**
     * A loopback port nothing listens on, for a check that must be refused.
     *
     * `ServerSocket(0)` is not enough. On macOS a new server socket has `SO_REUSEADDR` on, and a
     * wildcard bind with it is handed ports another socket is already listening on: in a measured
     * run, every one of 40 held ports in 40 000 draws. A silent listener on such a port turns the
     * refusal into a wait the test can only time out of. With `SO_REUSEADDR` off and bound to
     * 127.0.0.1, the kernel skips ports other sockets are listening on (none in 40 000 draws).
     */
    private fun closedLoopbackPort(): Int = ServerSocket().use { socket ->
        socket.reuseAddress = false
        socket.bind(InetSocketAddress(LOOPBACK, 0))
        socket.localPort
    }

    /** Fails at once, naming [port], when something answers on it — rather than at the check's timeout. */
    private fun assertRefused(port: Int) = Socket().use { socket ->
        assertThrows("port $port answers; the test needs one nothing listens on", ConnectException::class.java) {
            socket.connect(InetSocketAddress(LOOPBACK, port), PROBE_CONNECT_TIMEOUT_MS)
        }
    }

    private fun json(body: String, code: Int = 200): MockResponse =
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    private val openAiList =
        """{"object":"list","data":[{"id":"qwen2.5-7b-instruct","object":"model","created":1,"owned_by":"vllm"},""" +
            """{"id":"llama-3.1-8b","object":"model","created":1,"owned_by":"vllm"}]}"""

    /** LM Studio's list, shaped as its server log shows it: no `created` on any entry. */
    private val lmStudioList =
        """{"data":[{"id":"qwen2.5-coder-7b-instruct","object":"model","owned_by":"organization_owner"},""" +
            """{"id":"google/gemma-3-4b","object":"model","owned_by":"organization_owner"},""" +
            """{"id":"text-embedding-nomic-embed-text-v1.5","object":"model","owned_by":"organization_owner"}],""" +
            """"object":"list"}"""

    /** The least a list can carry and still name its models. */
    private val idOnlyList = """{"data":[{"id":"m"}]}"""

    private suspend fun checkOwn(key: String? = null): ConnectionCheckResult {
        approved.value = setOf(origin)
        return withTimeout(15.seconds) {
            checker().check(CloudProvider.OPENAI_COMPATIBLE, ProviderConnectionDraft(key, server.url("/v1").toString()))
        }
    }

    @Test
    fun `given a server the user runs without a key when checked then its list is read at v1 models`() = bounded {
        server.enqueue(json(openAiList))

        val result = checkOwn()

        val request = server.taken()
        assertEquals(ConnectionCheckResult.Reachable(listOf("qwen2.5-7b-instruct", "llama-3.1-8b")), result)
        assertEquals("GET", request.method)
        assertEquals("/v1/models", request.target)
        assertNull(request.headers["Authorization"])
        verify(exactly = 1) { tracker.recordOutbound() }
    }

    @Test
    fun `given a server the user runs with a key when checked then the key is sent as a Bearer token`() = bounded {
        server.enqueue(json(openAiList))

        checkOwn(key = " sk-own ")

        assertEquals("Bearer sk-own", server.taken().headers["Authorization"])
    }

    @Test
    fun `given LM Studio's list without created when checked then every model is listed`() = bounded {
        server.enqueue(json(lmStudioList))

        val result = checkOwn()

        assertEquals(
            ConnectionCheckResult.Reachable(
                listOf("qwen2.5-coder-7b-instruct", "google/gemma-3-4b", "text-embedding-nomic-embed-text-v1.5"),
            ),
            result,
        )
    }

    @Test
    fun `given entries that carry only an id when each OpenAI-API provider is checked then the ids are listed`() =
        bounded {
            approved.value = setOf(origin)
            server.enqueue(json(idOnlyList))
            server.enqueue(json(idOnlyList))
            server.enqueue(json("""{"data":{"label":"sk-or-v1-abc","usage":0}}"""))
            server.enqueue(json(idOnlyList))

            val own = checkOwn()
            val groq = checker(routeHosted = true).check(CloudProvider.GROQ, ProviderConnectionDraft("gsk-x", null))
            val openRouter = checker(
                routeHosted = true,
            ).check(CloudProvider.OPENROUTER, ProviderConnectionDraft("sk-or-x", null))

            val listed = ConnectionCheckResult.Reachable(listOf("m"))
            assertEquals(listOf(listed, listed, listed), listOf(own, groq, openRouter))
        }

    @Test
    fun `given JSON without a data array when a server the user runs is checked then it is no model list`() = bounded {
        server.enqueue(json("""{"object":"list"}"""))
        server.enqueue(json("""{"data":{"id":"m"}}"""))

        val failures = List(2) { (checkOwn() as ConnectionCheckResult.Failed).failure }

        assertEquals(listOf(ConnectionFailure.NoModelList, ConnectionFailure.NoModelList), failures)
    }

    @Test
    fun `given Ollama when checked then its tags are read in one request`() = bounded {
        approved.value = setOf(origin)
        server.enqueue(json("""{"models":[{"name":"llama3.2:3b","size":1},{"name":"qwen3:8b","size":2}]}"""))

        val result = checker().check(CloudProvider.OLLAMA, ProviderConnectionDraft(null, origin))

        assertEquals(ConnectionCheckResult.Reachable(listOf("llama3.2:3b", "qwen3:8b")), result)
        assertEquals("/api/tags", server.taken().target)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `given an answer that is not a model list when checked then it says so`() = bounded {
        approved.value = setOf(origin)
        server.enqueue(json("""{"version":"0.5"}"""))
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "text/html").body("<html/>").build())

        val ollama = checker().check(CloudProvider.OLLAMA, ProviderConnectionDraft(null, origin))
        val page = checkOwn()

        val host = server.url("/").host
        assertEquals(ConnectionCheckResult.Failed(host, ConnectionFailure.NoModelList), ollama)
        assertEquals(ConnectionCheckResult.Failed(host, ConnectionFailure.NoModelList), page)
    }

    @Test
    fun `given the answers a server can give when checked then each is named`() = bounded {
        server.enqueue(json("""{"detail":"Not Found"}""", code = 404))
        server.enqueue(json("{}", code = 401))
        server.enqueue(MockResponse.Builder().code(429).addHeader("Retry-After", "7").build())
        server.enqueue(json("{}", code = 503))

        val failures = List(4) { (checkOwn() as ConnectionCheckResult.Failed).failure }

        assertEquals(
            listOf(
                ConnectionFailure.NotFound(server.url("/v1/models").toString()),
                ConnectionFailure.Unauthorized(401, keySent = false),
                ConnectionFailure.RateLimited(7.seconds),
                ConnectionFailure.ServerError(503),
            ),
            failures,
        )
    }

    @Test
    fun `given a redirect to an address that was not approved when checked then it is refused and not followed`() =
        bounded {
            server.enqueue(
                MockResponse.Builder().code(302).addHeader("Location", elsewhere.url("/v1/models").toString()).build(),
            )

            val result = checkOwn() as ConnectionCheckResult.Failed

            assertTrue("${result.failure}", result.failure is ConnectionFailure.RedirectRefused)
            assertEquals(0, elsewhere.requestCount)
        }

    @Test
    fun `given nothing listening on the port when checked then the connection was refused`() = bounded {
        val port = closedLoopbackPort()
        assertRefused(port)
        val closed = "http://127.0.0.1:$port"
        approved.value = setOf(closed)

        val result = withTimeout(15.seconds) {
            checker().check(CloudProvider.OPENAI_COMPATIBLE, ProviderConnectionDraft(null, "$closed/v1"))
        }

        assertEquals(ConnectionCheckResult.Failed("127.0.0.1", ConnectionFailure.ConnectionRefused), result)
    }

    @Test
    fun `given listeners on the next loopback ports when a closed port is drawn then none of theirs is handed out`() {
        // macOS hands out ephemeral ports in order, so these are the ports the next draws reach first.
        val start = startBelowHighestPort(::closedLoopbackPort)
        val listeners = portsAfter(start).mapNotNull { port ->
            try {
                ServerSocket(port, 0, LOOPBACK)
            } catch (_: BindException) {
                null
            }
        }
        try {
            val held = listeners.map { it.localPort }.toSet()
            assertTrue("no port past $start could be held, so nothing would be tested", held.isNotEmpty())
            repeat(held.size + 1) {
                val port = closedLoopbackPort()
                assertTrue("port $port is held by a listener", port !in held)
                assertRefused(port)
            }
        } finally {
            listeners.forEach { it.close() }
        }
    }

    @Test
    fun `given a draw near the highest port when the ports after it are listed then none is past the highest port`() {
        // A draw of 65530 once listed 65536, and ServerSocket refused it with an IllegalArgumentException.
        assertEquals(65531..65535, portsAfter(65530))
        assertEquals(1, portsAfter(HIGHEST_PORT - 1).count())
    }

    @Test
    fun `given the highest port is drawn when a start is picked then the next draw is taken`() {
        val draws = ArrayDeque(listOf(HIGHEST_PORT, 49_152))

        val start = startBelowHighestPort(draws::removeFirst)

        assertEquals(49_152, start)
        assertFalse("a start must leave a port after it", portsAfter(start).isEmpty())
    }

    /**
     * The [HELD_LISTENERS] ports just past [start], cut at [HIGHEST_PORT]: macOS hands out
     * ephemeral ports up to 65535, and `ServerSocket` refuses a larger number outright.
     */
    private fun portsAfter(start: Int): IntRange = start + 1..minOf(start + HELD_LISTENERS, HIGHEST_PORT)

    /**
     * The first of [draw]'s ports with a port after it. The highest port has none, so the premise
     * test would hold nothing; macOS wraps to the bottom of its range on the next draw.
     */
    private fun startBelowHighestPort(draw: () -> Int): Int =
        generateSequence(draw).take(MAX_START_DRAWS).first { it < HIGHEST_PORT }

    @Test
    fun `given OpenRouter when checked then its key is checked first, and a rejected one stops the check`() = bounded {
        approved.value = setOf(origin)
        server.enqueue(json("""{"error":{"message":"User not found.","code":401}}""", code = 401))

        val result = checker(
            routeHosted = true,
        ).check(CloudProvider.OPENROUTER, ProviderConnectionDraft("sk-or-x", null))

        val request = server.taken()
        assertEquals("/api/v1/key", request.target)
        assertEquals("Bearer sk-or-x", request.headers["Authorization"])
        assertEquals(
            ConnectionCheckResult.Failed("openrouter.ai", ConnectionFailure.Unauthorized(401, true)),
            result,
        )
        assertEquals("the model list is not asked after a rejected key", 1, server.requestCount)
    }

    @Test
    fun `given OpenRouter with a good key when checked then the list follows the key check`() = bounded {
        approved.value = setOf(origin)
        server.enqueue(json("""{"data":{"label":"sk-or-v1-abc","usage":0}}"""))
        server.enqueue(json(openAiList))

        val result = checker(
            routeHosted = true,
        ).check(CloudProvider.OPENROUTER, ProviderConnectionDraft("sk-or-x", null))

        assertEquals(listOf("/api/v1/key", "/api/v1/models"), List(2) { server.taken().target })
        assertEquals(ConnectionCheckResult.Reachable(listOf("qwen2.5-7b-instruct", "llama-3.1-8b")), result)
    }

    @Test
    fun `given Groq when checked then its list is read at its OpenAI path`() = bounded {
        approved.value = setOf(origin)
        server.enqueue(json(openAiList))

        checker(routeHosted = true).check(CloudProvider.GROQ, ProviderConnectionDraft("gsk-x", null))

        assertEquals("/openai/v1/models", server.taken().target)
    }

    @Test
    fun `given Google rejecting the key with its 400 when checked then the key was rejected`() = bounded {
        approved.value = setOf(origin)
        server.enqueue(
            json(
                """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.",""" +
                    """"status":"INVALID_ARGUMENT","details":[{"reason":"API_KEY_INVALID"}]}}""",
                code = 400,
            ),
        )

        val result = checker(routeHosted = true).check(CloudProvider.GOOGLE, ProviderConnectionDraft("AIza-x", null))

        assertEquals(
            ConnectionCheckResult.Failed(
                "generativelanguage.googleapis.com",
                ConnectionFailure.Unauthorized(400, true),
            ),
            result,
        )
    }

    @Test
    fun `given a refusal before sending when checked then nothing is sent and the indicator hears nothing`() = bounded {
        localOnly.value = true
        val blocked = checker().check(CloudProvider.OPENAI, ProviderConnectionDraft("sk", null))
        localOnly.value = false
        val noKey = checker().check(CloudProvider.GROQ, ProviderConnectionDraft(" ", null))
        val public = checker().check(
            CloudProvider.OPENAI_COMPATIBLE,
            ProviderConnectionDraft(null, "http://203.0.113.7/v1"),
        )
        val unapproved = checker().check(CloudProvider.OLLAMA, ProviderConnectionDraft(null, origin))

        assertEquals(ConnectionCheckResult.Refused(ConnectionRefusal.BlockedByLocalOnlyMode), blocked)
        assertEquals(ConnectionCheckResult.Refused(ConnectionRefusal.MissingKey), noKey)
        assertEquals(ConnectionCheckResult.Refused(AddressRefusal.PublicCleartext("203.0.113.7")), public)
        assertEquals(ConnectionCheckResult.Refused(AddressRefusal.CleartextNeedsApproval(origin)), unapproved)
        assertEquals(0, server.requestCount)
        verify(exactly = 0) { tracker.recordOutbound() }
    }

    @Test
    fun `given each provider when its destination is asked then it is the host its check asks`() {
        val checker = checker()

        assertEquals("api.openai.com", checker.destination(CloudProvider.OPENAI, null))
        assertEquals("api.anthropic.com", checker.destination(CloudProvider.ANTHROPIC, null))
        assertEquals("generativelanguage.googleapis.com", checker.destination(CloudProvider.GOOGLE, null))
        assertEquals("api.deepseek.com", checker.destination(CloudProvider.DEEPSEEK, null))
        assertEquals("openrouter.ai", checker.destination(CloudProvider.OPENROUTER, "ignored"))
        assertEquals("api.groq.com", checker.destination(CloudProvider.GROQ, null))
        assertEquals(
            "192.168.1.20",
            checker.destination(CloudProvider.OPENAI_COMPATIBLE, " http://192.168.1.20:8000/v1"),
        )
        assertEquals("192.168.1.20", checker.destination(CloudProvider.OLLAMA, "http://192.168.1.20:11434"))
        assertNull(checker.destination(CloudProvider.OPENAI_COMPATIBLE, " "))
    }

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")

        /** Listeners the premise test holds on the ports just past a fresh draw. */
        const val HELD_LISTENERS = 20

        /** The highest TCP port number. */
        const val HIGHEST_PORT = 65_535

        /** Draws the premise test makes for a start below [HIGHEST_PORT]; the second already wraps. */
        const val MAX_START_DRAWS = 3

        /** A refused connect on loopback returns at once; anything slower is not a refusal. */
        const val PROBE_CONNECT_TIMEOUT_MS = 1_000
    }
}
