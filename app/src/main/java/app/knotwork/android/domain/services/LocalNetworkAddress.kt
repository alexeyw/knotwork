package app.knotwork.android.domain.services

/**
 * Says whether an IP address belongs to what Android calls the local network — the addresses an
 * app that targets Android 17 may reach only with the `ACCESS_LOCAL_NETWORK` permission.
 *
 * Not the same set as [HttpRequestPolicy.isLoopbackOrPrivateHost], which answers whether plain
 * HTTP may be offered: that one takes in this device and the Yggdrasil range, which Android does
 * not guard, and leaves out link-local and carrier-grade NAT addresses, which it does. So the two
 * rules are kept apart.
 *
 * The ranges are the ones Android documents
 * (https://developer.android.com/privacy-and-security/local-network-definition):
 * - IPv4: `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, link-local `169.254.0.0/16` and
 *   carrier-grade NAT `100.64.0.0/10`;
 * - IPv6: link-local `fe80::/10`, and "directly-connected routes". The second is a property of the
 *   network the phone is on, not of an address; of it this rule knows only the unique local
 *   addresses, `fc00::/7`. A device on the same network known by a *global* IPv6 address is
 *   guarded by Android and not recognised here.
 *
 * Android leaves traffic through a VPN alone, whatever the address; an address cannot tell that
 * either. A `true` therefore means "Android may stop this", never "Android stopped this".
 */
object LocalNetworkAddress {

    /**
     * Whether [address] is in one of the ranges above.
     *
     * @param address The address in network byte order: 4 bytes for IPv4, 16 for IPv6, as
     *   `InetAddress.getAddress` returns it.
     * @return `true` for a local network address; `false` for any other, for this device, and for
     *   an array of any other length.
     */
    fun isLocal(address: ByteArray): Boolean = when (address.size) {
        IPV4_BYTES -> isLocalIpv4(address.unsigned(0), address.unsigned(1))
        IPV6_BYTES -> isLocalIpv6(address.unsigned(0), address.unsigned(1))
        else -> false
    }

    private fun isLocalIpv4(first: Int, second: Int): Boolean = when (first) {
        CLASS_A_FIRST -> true
        CLASS_B_FIRST -> second in CLASS_B_SECOND
        CLASS_C_FIRST -> second == CLASS_C_SECOND
        LINK_LOCAL_FIRST -> second == LINK_LOCAL_SECOND
        CARRIER_NAT_FIRST -> second in CARRIER_NAT_SECOND
        else -> false
    }

    private fun isLocalIpv6(first: Int, second: Int): Boolean =
        first and SEVEN_BITS == UNIQUE_LOCAL_FIRST || (first == LINK_LOCAL_V6_FIRST && second in LINK_LOCAL_V6_SECOND)

    private fun ByteArray.unsigned(index: Int): Int = this[index].toInt() and BYTE_MASK

    private const val IPV4_BYTES = 4
    private const val IPV6_BYTES = 16
    private const val BYTE_MASK = 0xff

    /** `10.0.0.0/8`. */
    private const val CLASS_A_FIRST = 10

    /** `172.16.0.0/12`. */
    private const val CLASS_B_FIRST = 172
    private val CLASS_B_SECOND = 16..31

    /** `192.168.0.0/16`. */
    private const val CLASS_C_FIRST = 192
    private const val CLASS_C_SECOND = 168

    /** `169.254.0.0/16`. */
    private const val LINK_LOCAL_FIRST = 169
    private const val LINK_LOCAL_SECOND = 254

    /** `100.64.0.0/10`. */
    private const val CARRIER_NAT_FIRST = 100
    private val CARRIER_NAT_SECOND = 64..127

    /** `fc00::/7`: the top seven bits of the first byte. */
    private const val SEVEN_BITS = 0xfe
    private const val UNIQUE_LOCAL_FIRST = 0xfc

    /** `fe80::/10`: the first byte, and the second with its top two bits `10`. */
    private const val LINK_LOCAL_V6_FIRST = 0xfe
    private val LINK_LOCAL_V6_SECOND = 0x80..0xbf
}
