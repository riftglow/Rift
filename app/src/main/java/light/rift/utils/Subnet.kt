package light.rift.utils

import light.rift.ktx.parseNumericAddress
import java.net.InetAddress

/**
 * CIDR value plus the byte math behind it.
 *
 * Rift's own implementation (de-NekoBox stage 3): all prefix/matching
 * decisions live in [SubnetMath] as pure functions over raw address
 * bytes, pinned by unit tests; this class only binds them to
 * [InetAddress]. Parsing semantics are unchanged from the previous
 * version — no prefix means host route, out-of-range prefix or
 * non-numeric address means null, a wrong address family for
 * [fromString]'s length check is a hard error.
 */
class Subnet(val address: InetAddress, val prefixSize: Int) : Comparable<Subnet> {

    init {
        require(SubnetMath.isValidPrefix(address.address.size, prefixSize)) {
            "prefixSize $prefixSize not in 0..${address.address.size * 8}"
        }
    }

    override fun toString(): String =
        SubnetMath.format(address.hostAddress, address.address.size, prefixSize)

    override fun compareTo(other: Subnet): Int = SubnetMath.compare(
        address.address, prefixSize, other.address.address, other.prefixSize
    )

    override fun equals(other: Any?): Boolean =
        other is Subnet && prefixSize == other.prefixSize && address == other.address

    override fun hashCode(): Int = 31 * address.hashCode() + prefixSize

    /**
     * Immutable snapshot of an address + prefix, used where routes are
     * compared/matched without holding [InetAddress] objects.
     * Ordering is by raw signed bytes only (prefix ignored), matching
     * the historical behaviour callers sort by.
     */
    class Immutable(private val bytes: ByteArray, private val prefixSize: Int = 0) {

        fun matches(other: Immutable): Boolean = matches(other.bytes)

        fun matches(candidate: ByteArray): Boolean =
            SubnetMath.matches(bytes, prefixSize, candidate)

        companion object : Comparator<Immutable> {
            override fun compare(a: Immutable, b: Immutable): Int =
                SubnetMath.compareSignedBytes(a.bytes, b.bytes)
        }
    }

    companion object {
        fun fromString(value: String, lengthCheck: Int = -1): Subnet? {
            val slash = value.indexOf('/')
            val hostPart = if (slash < 0) value else value.substring(0, slash)
            val address = hostPart.parseNumericAddress() ?: return null
            check(lengthCheck < 0 || address.address.size == lengthCheck)
            if (slash < 0) return Subnet(address, address.address.size * 8)
            // Everything after the first slash must be the prefix number;
            // a second slash makes toIntOrNull fail, same as before.
            val prefix = value.substring(slash + 1).toIntOrNull() ?: return null
            if (!SubnetMath.isValidPrefix(address.address.size, prefix)) return null
            return Subnet(address, prefix)
        }
    }
}

/** Pure CIDR byte math; no Android or [InetAddress] dependency. */
object SubnetMath {

    fun isValidPrefix(addressBytes: Int, prefixSize: Int): Boolean =
        prefixSize in 0..addressBytes * 8

    /** Host routes print bare, anything shorter keeps its `/prefix`. */
    fun format(hostAddress: String, addressBytes: Int, prefixSize: Int): String =
        if (prefixSize == addressBytes * 8) hostAddress else "$hostAddress/$prefixSize"

    /**
     * True when [candidate] falls inside the network [network]/[prefixSize].
     * Different address families never match. Only the first
     * [prefixSize] bits are compared; the boundary byte is masked.
     */
    fun matches(network: ByteArray, prefixSize: Int, candidate: ByteArray): Boolean {
        if (network.size != candidate.size) return false
        val fullBytes = prefixSize / 8
        for (i in 0 until fullBytes) {
            if (network[i] != candidate[i]) return false
        }
        val remainingBits = prefixSize % 8
        if (remainingBits == 0) return true
        val mask = (0xFF shl (8 - remainingBits)) and 0xFF
        return (network[fullBytes].toInt() and mask) ==
            (candidate[fullBytes].toInt() and mask)
    }

    /**
     * Subnet ordering: shorter address family first (IPv4 before IPv6),
     * then unsigned byte order, then shorter prefix first.
     */
    fun compare(a: ByteArray, aPrefix: Int, b: ByteArray, bPrefix: Int): Int {
        if (a.size != b.size) return a.size.compareTo(b.size)
        for (i in a.indices) {
            val diff = (a[i].toInt() and 0xFF).compareTo(b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return aPrefix.compareTo(bPrefix)
    }

    /**
     * Raw signed-byte ordering for [Subnet.Immutable]; families must
     * match, which callers guarantee by construction.
     */
    fun compareSignedBytes(a: ByteArray, b: ByteArray): Int {
        check(a.size == b.size)
        for (i in a.indices) {
            val diff = a[i].compareTo(b[i])
            if (diff != 0) return diff
        }
        return 0
    }
}
