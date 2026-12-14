package app.knotwork.android.domain.services

/**
 * Reads an IPv6 address literal strictly, and says whether it names this device or a private
 * network.
 *
 * ### Why the reading is strict
 *
 * The clients that open a connection do not agree on what a bracketed host is. OkHttp validates
 * the literal and hands back its canonical form; Ktor hands back whatever stands before the
 * port, so for `http://[fd00::1].evil.example` it names a host that is not an address at all.
 * A rule that looked only at the leading group would call that URL private. So a host counts as
 * an IPv6 address here only when the whole of it is one: hexadecimal groups, at most one `::`,
 * exactly 128 bits.
 *
 * Three spellings a resolver would accept are refused on purpose:
 * - a **zone id** (`fe80::1%wlan0`) — a link-local address is the only kind that needs one, and
 *   none of them is private under this rule;
 * - an **embedded IPv4 tail** (`::ffff:192.168.1.42`, `fd00::1.2.3.4`) — one more spelling per
 *   address for the parsers to disagree on, and nobody types their server that way;
 * - anything that is not an ASCII hexadecimal digit or a colon, brackets included.
 *
 * ### Which addresses are private
 *
 * - `::1` — loopback, this device (RFC 4291 §2.5.3).
 * - `fc00::/7` — unique local addresses, the IPv6 counterpart of the RFC 1918 ranges
 *   (RFC 4193).
 * - `200::/7` — the range the Yggdrasil overlay network gives its nodes and their subnets.
 *   The project documents its traffic as encrypted end to end by the overlay; that is the
 *   reason plain HTTP to such an address is offered for approval, and it is the project's
 *   statement, not something this app checks.
 *
 * Link-local addresses (`fe80::/10`) are left out: such an address is written with a zone id,
 * and neither this reader nor OkHttp accepts one.
 */
object Ipv6Literal {

    /**
     * Parses [text] as an IPv6 address.
     *
     * @param text The address without brackets, in any letter case.
     * @return The eight 16-bit groups, most significant first, or `null` when [text] is not one
     *   whole IPv6 address in the hexadecimal-groups form.
     */
    fun parse(text: String): List<Int>? {
        if (text.isEmpty() || text.any { !it.isAsciiHexDigit() && it != SEPARATOR }) return null
        val runs = text.split(GAP)
        return when (runs.size) {
            1 -> groupsOf(text)?.takeIf { it.size == GROUP_COUNT }
            2 -> expand(head = groupsOf(runs[0]), tail = groupsOf(runs[1]))
            // A second `::` leaves the address ambiguous.
            else -> null
        }
    }

    /** Joins the groups on both sides of a `::`, which stands for at least one group of zeros. */
    private fun expand(head: List<Int>?, tail: List<Int>?): List<Int>? {
        if (head == null || tail == null) return null
        val zeros = GROUP_COUNT - head.size - tail.size
        return if (zeros < 1) null else head + List(zeros) { 0 } + tail
    }

    /**
     * Whether [text] is the loopback address or lies in a private range — `::1`, `fc00::/7` or
     * `200::/7`.
     *
     * @param text The address without brackets.
     * @return `true` only for a well-formed literal in one of those ranges; `false` for every
     *   other address and for text [parse] refuses.
     */
    fun isLoopbackOrPrivate(text: String): Boolean {
        val groups = parse(text) ?: return false
        val prefix = groups.first() and SEVEN_BIT_PREFIX_MASK
        return groups == LOOPBACK || prefix == UNIQUE_LOCAL_PREFIX || prefix == YGGDRASIL_PREFIX
    }

    /** Splits a run of `:`-separated groups; an empty run is no groups, an empty group is an error. */
    private fun groupsOf(run: String): List<Int>? {
        if (run.isEmpty()) return emptyList()
        return run.split(SEPARATOR).map { group ->
            if (group.length !in 1..MAX_GROUP_DIGITS) return null
            group.toInt(HEX_RADIX)
        }
    }

    private fun Char.isAsciiHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private const val SEPARATOR = ':'
    private const val GAP = "::"
    private const val GROUP_COUNT = 8
    private const val MAX_GROUP_DIGITS = 4
    private const val HEX_RADIX = 16

    /** The top seven bits of the first group — both private ranges are `/7`. */
    private const val SEVEN_BIT_PREFIX_MASK = 0xfe00

    /** `fc00::/7`. */
    private const val UNIQUE_LOCAL_PREFIX = 0xfc00

    /** `200::/7`. */
    private const val YGGDRASIL_PREFIX = 0x0200

    private val LOOPBACK = listOf(0, 0, 0, 0, 0, 0, 0, 1)
}
