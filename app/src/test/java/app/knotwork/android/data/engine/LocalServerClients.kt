package app.knotwork.android.data.engine

import ai.koog.http.client.KoogHttpClient
import ai.koog.http.client.ktor.KtorKoogHttpClient
import ai.koog.prompt.executor.clients.LLMClient
import app.knotwork.android.data.engine.retry.CloudRetryWrapper
import app.knotwork.android.data.network.FakeLocalNetworkAccess
import app.knotwork.android.domain.models.CloudProvider
import app.knotwork.android.domain.repositories.ApiKeyRepository
import app.knotwork.android.domain.repositories.NetworkSettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import mockwebserver3.MockWebServer

/**
 * The clients a run uses for the hosted providers, sending to a local server: built by the
 * production [KoogClientFactory], so the path, the headers and the body are the ones the provider
 * would receive.
 */
internal object LocalServerClients {

    /**
     * Builds the client of [provider] with the provider's fixed address replaced by [server]'s.
     *
     * @param provider A hosted provider whose address the app does not ask for.
     * @param server The local server that receives every request.
     * @return The client; the caller closes it.
     */
    fun client(provider: CloudProvider, server: MockWebServer): LLMClient {
        val settings = mockk<NetworkSettings> {
            every { blockNetworkFromLocalModel } returns flowOf(false)
            every { approvedCleartextOrigins } returns flowOf(emptySet())
        }
        val factory = KoogClientFactory(
            apiKeyRepository = mockk<ApiKeyRepository>(),
            modelNetworkGate = ModelNetworkGate(settings),
            retryWrapper = CloudRetryWrapper(settings),
            localNetwork = FakeLocalNetworkAccess(),
        )
        return factory.checkClient(provider, apiKey = "test-key", baseUrl = null, http = LocalServerHttp(server))
    }
}

/** Koog's transport with every client's address replaced by [server]'s. */
private class LocalServerHttp(private val server: MockWebServer) : KoogHttpClient.Factory {
    override fun create(
        clientName: String,
        baseUrl: String,
        headers: Map<String, String>,
        queryParameters: Map<String, String>,
        requestTimeoutMillis: Long,
        connectTimeoutMillis: Long,
        socketTimeoutMillis: Long,
        json: Json,
    ): KoogHttpClient = KtorKoogHttpClient.Factory().create(
        clientName = clientName,
        baseUrl = server.url("/").toString().trimEnd('/'),
        headers = headers,
        queryParameters = queryParameters,
        requestTimeoutMillis = requestTimeoutMillis,
        connectTimeoutMillis = connectTimeoutMillis,
        socketTimeoutMillis = socketTimeoutMillis,
        json = json,
    )
}
