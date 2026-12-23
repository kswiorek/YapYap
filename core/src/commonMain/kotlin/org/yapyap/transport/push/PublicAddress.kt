package org.yapyap.transport.push

/**
 * Whether [address], an IPv4 or IPv6 address in network byte order, is one on the public internet. False for this
 * device, private and link-local networks, multicast and every other special-purpose block of RFC 6890, also when an
 * IPv6 address only wraps such an IPv4 one.
 */
internal fun isPublicAddress(address: ByteArray): Boolean = when (address.size) {
    IPV4_BYTES -> IPV4_SPECIAL.none { it.contains(address) }
    IPV6_BYTES -> {
        val embedded = IPV4_IN_IPV6.firstOrNull { (block, _) -> block.contains(address) }
        if (embedded != null) {
            isPublicAddress(address.copyOfRange(embedded.second, embedded.second + IPV4_BYTES))
        } else {
            IPV6_GLOBAL.contains(address) && IPV6_SPECIAL.none { it.contains(address) }
        }
    }

    else -> false
}

private const val IPV4_BYTES = 4
private const val IPV6_BYTES = 16

/** The addresses that share the first [bits] bits of [prefix], whose missing bytes are zero. */
private class AddressBlock(private val bits: Int, private vararg val prefix: Int) {
    fun contains(address: ByteArray): Boolean = (0 until bits).all { bit ->
        val mask = 0x80 shr (bit % 8)
        (address[bit / 8].toInt() and mask) == ((prefix.getOrNull(bit / 8) ?: 0) and mask)
    }
}

private val IPV4_SPECIAL = listOf(
    AddressBlock(8, 0),
    AddressBlock(8, 10),
    AddressBlock(10, 100, 64),
    AddressBlock(8, 127),
    AddressBlock(16, 169, 254),
    AddressBlock(12, 172, 16),
    AddressBlock(24, 192, 0, 0),
    AddressBlock(24, 192, 0, 2),
    AddressBlock(24, 192, 88, 99),
    AddressBlock(16, 192, 168),
    AddressBlock(15, 198, 18),
    AddressBlock(24, 198, 51, 100),
    AddressBlock(24, 203, 0, 113),
    // Multicast, reserved and broadcast.
    AddressBlock(3, 224),
)

/** The only block global unicast addresses are given out of. */
private val IPV6_GLOBAL = AddressBlock(3, 0x20)

private val IPV6_SPECIAL = listOf(
    // IETF protocol assignments (Teredo among them), documentation.
    AddressBlock(23, 0x20, 0x01),
    AddressBlock(32, 0x20, 0x01, 0x0d, 0xb8),
    AddressBlock(20, 0x3f, 0xff),
)

/** Blocks that carry an IPv4 address, with where it starts: IPv4-mapped, NAT64 and 6to4. */
private val IPV4_IN_IPV6 = listOf(
    AddressBlock(96, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff) to 12,
    AddressBlock(96, 0, 0x64, 0xff, 0x9b) to 12,
    AddressBlock(16, 0x20, 0x02) to 2,
)
