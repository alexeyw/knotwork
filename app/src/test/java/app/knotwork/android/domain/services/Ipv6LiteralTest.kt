package app.knotwork.android.domain.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [Ipv6Literal] — the strict reading of an IPv6 address and the three ranges the
 * app treats as this device or a private network.
 *
 * A wrong `true` lets a prompt leave unencrypted, so the refusals carry the weight: every
 * malformed spelling, and the first address on each side of every range.
 */
class Ipv6LiteralTest {

    @Test
    fun `given a full address when parsed then all eight groups are read`() {
        assertEquals(
            listOf(0x200, 0x1234, 0, 0, 0, 0, 0xabcd, 1),
            Ipv6Literal.parse("200:1234:0:0:0:0:ABCD:1"),
        )
    }

    @Test
    fun `given a compressed address when parsed then the gap is filled with zeros`() {
        assertEquals(listOf(0, 0, 0, 0, 0, 0, 0, 1), Ipv6Literal.parse("::1"))
        assertEquals(listOf(0, 0, 0, 0, 0, 0, 0, 0), Ipv6Literal.parse("::"))
        assertEquals(listOf(0xfd00, 0, 0, 0, 0, 0, 0, 0), Ipv6Literal.parse("fd00::"))
        assertEquals(listOf(0xfd00, 1, 0, 0, 0, 0, 2, 3), Ipv6Literal.parse("fd00:1::2:3"))
        // The gap may stand for a single group.
        assertEquals(listOf(1, 2, 3, 0, 5, 6, 7, 8), Ipv6Literal.parse("1:2:3::5:6:7:8"))
    }

    @Test
    fun `given leading zeros in a group when parsed then the value is the same`() {
        assertEquals(Ipv6Literal.parse("200::1"), Ipv6Literal.parse("0200::0001"))
    }

    @Test
    fun `given text that is not one whole address when parsed then there is none`() {
        listOf(
            "",
            ":",
            ":::",
            "fd00:::1",
            "1::2::3",
            "1:2:3:4:5:6:7",
            "1:2:3:4:5:6:7:8:9",
            "1:2:3:4:5:6:7::8",
            ":1:2:3:4:5:6:7",
            "1:2:3:4:5:6:7:",
            "fd00::12345",
            "fd00::g",
            "[fd00::1]",
            "fd00::1]",
            "fd00::1 ",
            "fd00::1.evil.example",
            "fd00::1%wlan0",
            "fe80::1%25wlan0",
            "::ffff:192.168.1.42",
            "fd00::1.2.3.4",
            "192.168.1.42",
            "localhost",
            // A full-width digit is a digit to `String.toInt`, and not part of an address.
            "fd00::" + Char(DIGIT_ONE_FULL_WIDTH),
        ).forEach { text -> assertNull("'$text' must not parse", Ipv6Literal.parse(text)) }
    }

    @Test
    fun `given loopback unique local and Yggdrasil addresses when judged then they are private`() {
        listOf(
            "::1",
            "0:0:0:0:0:0:0:1",
            "fc00::1",
            "fd12:3456:789a::1",
            "FDFF:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            "200::1",
            "200:1234:5678:9abc:def0:1234:5678:9abc",
            "0200::1",
            "300:1234::1",
            "3ff:ffff::1",
        ).forEach { text -> assertTrue("$text should be private", Ipv6Literal.isLoopbackOrPrivate(text)) }
    }

    @Test
    fun `given the first address outside each range when judged then it is not private`() {
        listOf(
            "::",
            "::2",
            "1::1",
            "1ff:ffff::1",
            "400::1",
            "fbff::1",
            "fe00::1",
            "2000::1",
            "2001:db8::1",
            "2200::1",
        ).forEach { text -> assertFalse("$text must not be private", Ipv6Literal.isLoopbackOrPrivate(text)) }
    }

    @Test
    fun `given a link-local address when judged then it is not private`() {
        // Unreachable without a zone id, and refused with one.
        assertFalse(Ipv6Literal.isLoopbackOrPrivate("fe80::1"))
        assertFalse(Ipv6Literal.isLoopbackOrPrivate("fe80::1%wlan0"))
    }

    @Test
    fun `given an IPv4-mapped address in hexadecimal when judged then it is not private`() {
        // ::ffff:c0a8:12a is 192.168.1.42; the rule for IPv4 is written for IPv4 literals.
        assertFalse(Ipv6Literal.isLoopbackOrPrivate("::ffff:c0a8:12a"))
    }

    private companion object {
        const val DIGIT_ONE_FULL_WIDTH = 0xFF11
    }
}
