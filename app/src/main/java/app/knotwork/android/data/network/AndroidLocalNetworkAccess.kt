package app.knotwork.android.data.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import app.knotwork.android.di.ApplicationScope
import app.knotwork.android.di.IoDispatcher
import app.knotwork.android.domain.repositories.LocalNetworkAccess
import app.knotwork.android.domain.services.CleartextPolicy
import app.knotwork.android.domain.services.LocalNetworkAddress
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.UnknownHostException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [LocalNetworkAccess] from the platform: the Android version, the permission, and the addresses
 * the host resolves to, judged by [LocalNetworkAddress].
 *
 * The version is asked first. Before Android 17 the permission does not exist, and asking for it
 * answers "denied" — read alone, that would call every connection on those phones blocked.
 *
 * A `.local` name counts as local without a lookup: looking one up is itself local network
 * traffic, so without the permission it does not resolve.
 *
 * The system resolver takes as long as it takes and does not notice a cancel. So a lookup runs in
 * [scope] and is waited for at most [lookupDeadlineMs]: saving a server, or stopping a run, does
 * not hang on a name server that does not answer.
 *
 * @property context Application context, for the permission.
 * @property scope Where a lookup nobody waits for any more runs to its end.
 * @property ioDispatcher Where a host name is looked up.
 */
@Singleton
class AndroidLocalNetworkAccess @Inject constructor(
    @ApplicationContext private val context: Context,
    @ApplicationScope private val scope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : LocalNetworkAccess {

    /** The Android version; replaced in tests, which run below the version that guards. */
    @VisibleForTesting
    internal var sdkInt: Int = Build.VERSION.SDK_INT

    /** The system resolver; replaced in tests. */
    @VisibleForTesting
    internal var resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }

    /** Longest wait for a lookup, in milliseconds; a test shortens it. */
    @VisibleForTesting
    internal var lookupDeadlineMs: Long = LOOKUP_DEADLINE_MS

    override suspend fun needsPermission(url: String): Boolean {
        if (sdkInt < Build.VERSION_CODES.CINNAMON_BUN || isGranted()) return false
        val host = CleartextPolicy.hostOf(url) ?: return false
        return host.endsWith(MDNS_SUFFIX, ignoreCase = true) || resolvesToLocalNetwork(host)
    }

    // Read only from Android 17 on: [needsPermission] checks the version, through a seam lint cannot follow.
    @SuppressLint("InlinedApi")
    private fun isGranted(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) ==
            PackageManager.PERMISSION_GRANTED

    private suspend fun resolvesToLocalNetwork(host: String): Boolean {
        val lookup = scope.async(ioDispatcher) {
            try {
                resolve(host).any { LocalNetworkAddress.isLocal(it.address) }
            } catch (_: UnknownHostException) {
                false
            }
        }
        return withTimeoutOrNull(lookupDeadlineMs) { lookup.await() } ?: false
    }

    private companion object {
        /** Names resolved by asking the devices on the network (RFC 6762). */
        const val MDNS_SUFFIX = ".local"

        /** Default of [lookupDeadlineMs]: a person waits for it on *Save*. */
        const val LOOKUP_DEADLINE_MS = 5_000L
    }
}
