package app.knotwork.android.domain.repositories

/**
 * Whether Android lets the app reach devices on the local network.
 *
 * From Android 17 on, an app that targets it needs a permission the user grants
 * (`ACCESS_LOCAL_NETWORK`, shown as *Nearby devices*). Without it nothing reports the block: the
 * connection is dropped and ends as a timeout, exactly like a server that is switched off. So the
 * app asks here in two places — before a connection the user starts, to know whether to show the
 * system's question, and after a connection failed, to name the cause.
 *
 * It never refuses a request on its own. Traffic through a VPN is not guarded, and the app cannot
 * tell from an address which way it will go; a request that might work is sent.
 */
interface LocalNetworkAccess {

    /**
     * Whether a connection to [url] needs the permission, and the user has not granted it.
     *
     * Resolves the host when it is a name — `https://home.example.com` may stand for a device in
     * the next room — so call it only for an address the app is about to connect to, or just did.
     *
     * @param url The address, with a scheme.
     * @return `true` when Android guards the address and the permission is missing; `false` when
     *   it is granted, before Android 17, for an address outside the local network, and for one
     *   that cannot be read, or resolved within a few seconds.
     */
    suspend fun needsPermission(url: String): Boolean
}
