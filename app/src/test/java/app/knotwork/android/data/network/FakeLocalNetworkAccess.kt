package app.knotwork.android.data.network

import app.knotwork.android.domain.repositories.LocalNetworkAccess
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [LocalNetworkAccess] with a fixed answer that remembers what it was asked about.
 *
 * @property missing Whether the permission is needed and missing, for every address.
 */
class FakeLocalNetworkAccess(@Volatile var missing: Boolean = false) : LocalNetworkAccess {

    /** Every address asked about, in order. */
    val asked = CopyOnWriteArrayList<String>()

    override suspend fun needsPermission(url: String): Boolean {
        asked += url
        return missing
    }
}
