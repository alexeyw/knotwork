package app.knotwork.android.data.network

import app.knotwork.android.domain.repositories.LocalNetworkAccess
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.api.ClientPlugin
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import java.io.IOException
import java.net.UnknownHostException

/**
 * A connection to a device on the local network failed while Android had not allowed the app to
 * reach any ([LocalNetworkAccess]).
 *
 * Its message is what a run shows for a step that could not reach its server, so it names the
 * cause and the way out; the settings forms word it themselves, in the interface language. No
 * retry keyword appears in it: asking again changes nothing until the user allows the access.
 *
 * @param host The host that was not reached.
 * @param cause The failure as the transport reported it.
 */
class LocalNetworkBlockedException(host: String, cause: IOException) :
    IOException(
        "Could not reach '$host': Android has not allowed Knotwork to connect to devices on the local network. " +
            "Allow \"Nearby devices\" in the app's permissions in Android settings, then run this again.",
        cause,
    )

/**
 * Names the cause of [failure] when it is the missing local network permission.
 *
 * Android reports the block as nothing but silence, so the cause is worked out: the connection
 * never opened, the address is on the local network, and the permission is missing. The first
 * matters because a VPN is not guarded: a server reached through one, which then answered too
 * slowly, was not blocked.
 *
 * @receiver The permission's state.
 * @param failure What the transport threw.
 * @param url The address the request was sent to.
 * @param host The host of [url], for the message.
 * @param connectDeadline Whether [failure] is a deadline that ran out before the connection
 *   opened; each HTTP stack reports that in its own way. A connect the system refused outright
 *   (`EPERM`) and a `.local` name that did not resolve are recognised here.
 * @return A [LocalNetworkBlockedException] around [failure], or [failure] itself.
 */
internal suspend fun LocalNetworkAccess.explain(
    failure: IOException,
    url: String,
    host: String,
    connectDeadline: Boolean,
): IOException {
    val neverConnected =
        connectDeadline || failure is UnknownHostException || failure.message.orEmpty().contains(NOT_PERMITTED)
    return if (neverConnected && needsPermission(url)) LocalNetworkBlockedException(host, failure) else failure
}

/**
 * A Ktor plugin that applies [explain] to every request a client sends, redirects included.
 *
 * @param localNetwork The permission's state.
 * @return The plugin, to `install`.
 */
internal fun localNetworkDiagnosis(localNetwork: LocalNetworkAccess): ClientPlugin<Unit> =
    createClientPlugin("KnotworkLocalNetworkDiagnosis") {
        on(Send) { request ->
            try {
                proceed(request)
            } catch (e: IOException) {
                throw localNetwork.explain(
                    failure = e,
                    url = request.url.buildString(),
                    host = request.url.host,
                    connectDeadline = e is ConnectTimeoutException,
                )
            }
        }
    }

/** The errno the system answers with when it refuses a socket operation outright. */
private const val NOT_PERMITTED = "EPERM"
