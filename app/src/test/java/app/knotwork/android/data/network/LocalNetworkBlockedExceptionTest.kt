package app.knotwork.android.data.network

import app.knotwork.android.data.engine.retry.CloudRetryPolicy
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** The cause behind a connection that did not open: [explain], and the Ktor plugin that applies it. */
class LocalNetworkBlockedExceptionTest {

    private val url = "http://192.168.1.20/mcp"

    private suspend fun FakeLocalNetworkAccess.explained(failure: IOException, connectDeadline: Boolean = false) =
        explain(failure, url, "192.168.1.20", connectDeadline)

    @Test
    fun `given a connection that never opened and no permission when explained then the block is named`() = runTest {
        val access = FakeLocalNetworkAccess(missing = true)
        val deadline = IOException("timeout")

        val explained = access.explained(deadline, connectDeadline = true)

        assertTrue("$explained", explained is LocalNetworkBlockedException)
        assertSame(deadline, explained.cause)
        assertTrue(explained.message, explained.message.orEmpty().contains("192.168.1.20"))
        assertTrue(access.explained(UnknownHostException("ha.local")) is LocalNetworkBlockedException)
        assertTrue(
            access.explained(ConnectException("connect failed: EPERM (Operation not permitted)"))
                is LocalNetworkBlockedException,
        )
    }

    @Test
    fun `given the permission when explained then the failure stays as it came`() = runTest {
        val deadline = IOException("timeout")

        assertSame(deadline, FakeLocalNetworkAccess(missing = false).explained(deadline, connectDeadline = true))
    }

    @Test
    fun `given a server that was reached when explained then the permission is not even asked about`() = runTest {
        // Through a VPN a local address is reached without the permission; what went wrong there is not the block.
        val access = FakeLocalNetworkAccess(missing = true)
        val refused = ConnectException("Connection refused")
        val silent = IOException("Socket timeout has expired")

        assertSame(refused, access.explained(refused))
        assertSame(silent, access.explained(silent))
        assertEquals(emptyList<String>(), access.asked)
    }

    @Test
    fun `given the block when a model call failed with it then it is not retried`() {
        val blocked = LocalNetworkBlockedException("192.168.1.20", ConnectTimeoutException("Connect timeout", null))

        assertFalse(CloudRetryPolicy.isRetryable(blocked))
    }

    private suspend fun failureOf(access: FakeLocalNetworkAccess, url: String, socketMs: Long = 5_000): Exception =
        HttpClient(OkHttp) {
            install(HttpTimeout) {
                connectTimeoutMillis = 400
                socketTimeoutMillis = socketMs
            }
            install(localNetworkDiagnosis(access))
        }.use { client ->
            try {
                client.get(url)
                error("expected the request to $url to fail")
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                e
            }
        }

    @Test
    fun `given an address that never answers when a client sends then the plugin names the block`() = runBlocking {
        UnansweredAddress().use { silent ->
            val url = "http://${silent.authority}/mcp"
            val access = FakeLocalNetworkAccess(missing = true)

            val blocked = failureOf(access, url)
            val allowed = failureOf(FakeLocalNetworkAccess(missing = false), url)

            assertTrue("$blocked", blocked is LocalNetworkBlockedException)
            assertEquals(listOf(url), access.asked)
            assertTrue("$allowed", allowed is ConnectTimeoutException)
        }
    }

    @Test
    fun `given a server that accepts and stays silent when a client sends then it is not called the block`() =
        runBlocking {
            MockWebServer().use { server ->
                server.start()
                server.enqueue(MockResponse.Builder().code(200).headersDelay(5, TimeUnit.SECONDS).build())
                val access = FakeLocalNetworkAccess(missing = true)

                val failure = failureOf(access, server.url("/mcp").toString(), socketMs = 300)

                assertFalse("$failure", failure is LocalNetworkBlockedException)
                assertEquals(emptyList<String>(), access.asked)
            }
        }
}
