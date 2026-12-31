package app.knotwork.android.domain.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.net.InetAddress

/** [LocalNetworkAddress] at both edges of every range Android documents as the local network. */
class LocalNetworkAddressTest {

    /** Literals only: `getByName` parses one without a lookup. */
    private fun isLocal(literal: String) = LocalNetworkAddress.isLocal(InetAddress.getByName(literal).address)

    @Test
    fun `given the edges of each guarded range when judged then the inside is local and the outside is not`() {
        val expected = mapOf(
            "9.255.255.255" to false,
            "10.0.0.0" to true,
            "10.255.255.255" to true,
            "11.0.0.0" to false,
            "172.15.255.255" to false,
            "172.16.0.0" to true,
            "172.31.255.255" to true,
            "172.32.0.0" to false,
            "192.167.255.255" to false,
            "192.168.0.0" to true,
            "192.168.255.255" to true,
            "192.169.0.0" to false,
            "169.253.255.255" to false,
            "169.254.0.0" to true,
            "169.254.255.255" to true,
            "169.255.0.0" to false,
            "100.63.255.255" to false,
            "100.64.0.0" to true,
            "100.127.255.255" to true,
            "100.128.0.0" to false,
            "fbff::1" to false,
            "fc00::1" to true,
            "fdff::1" to true,
            "fe00::1" to false,
            "fe7f::1" to false,
            "fe80::1" to true,
            "febf::1" to true,
            "fec0::1" to false,
        )

        assertEquals(expected, expected.mapValues { (address, _) -> isLocal(address) })
    }

    @Test
    fun `given this device or a public address when judged then it is not local`() {
        val outside = listOf("127.0.0.1", "::1", "8.8.8.8", "203.0.113.7", "2001:4860:4860::8888")

        assertEquals(emptyList<String>(), outside.filter(::isLocal))
    }

    @Test
    fun `given bytes that are no address when judged then they are not local`() {
        assertFalse(LocalNetworkAddress.isLocal(byteArrayOf()))
        assertFalse(LocalNetworkAddress.isLocal(byteArrayOf(10, 0, 0)))
    }
}
