package com.lavrox.ipwho.ktor

/**
 * Reads IP addresses without ever asking a name server, which `InetAddress.getByName`
 * does for text that is not an address.
 */
internal object IpAddresses {
    /**
     * A public address. IPv4 addresses are cached one by one; IPv6 addresses by their
     * /64, the block one connection usually gets.
     */
    data class Address(val text: String, val cacheKey: String)

    private val bracketed = Regex("""\[(.*)](:\d+)?""")
    private val ipv4WithPort = Regex("""([0-9.]+):\d+""")
    private val ipv4Part = Regex("0|[1-9][0-9]{0,2}")
    private val ipv6Group = Regex("[0-9a-fA-F]{1,4}")

    private class Range(val network: ByteArray, val bits: Int) {
        fun contains(address: ByteArray): Boolean = address.size == network.size &&
            (0 until bits).all { i ->
                val mask = 0x80 shr (i % 8)
                (address[i / 8].toInt() and mask) == (network[i / 8].toInt() and mask)
            }
    }

    // Private, local and reserved ranges have no location, and asking about them
    // still uses a lookup, so these are not sent.
    private val notPublic: List<Range> = listOf(
        "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
        "172.16.0.0/12", "192.168.0.0/16", "192.0.0.0/24", "192.0.2.0/24", "198.18.0.0/15",
        "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4", "::/128",
        "::1/128", "64:ff9b::/96", "2001:db8::/32", "fc00::/7", "fe80::/10", "ff00::/8",
    ).map { Range(parse(it.substringBefore('/'))!!, it.substringAfter('/').toInt()) }

    /** Returns the public address in the value, or null. */
    fun publicAddress(value: String?): Address? {
        if (value == null || value.length > 128) return null
        var ip = value.trim()
        // Some load balancers add a port: 203.0.113.7:5555 or [2001:db8::1]:5555.
        ip = bracketed.matchEntire(ip)?.groupValues?.get(1)
            ?: ipv4WithPort.matchEntire(ip)?.groupValues?.get(1)
            ?: ip
        ip = ip.substringBefore('%') // zone ID
        var bytes = parse(ip) ?: return null
        // An IPv4 address written as IPv6, in any spelling, is looked up as IPv4.
        if (bytes.size == 16 && isMappedIpv4(bytes)) {
            bytes = bytes.copyOfRange(12, 16)
            ip = bytes.joinToString(".") { (it.toInt() and 255).toString() }
        }
        if (notPublic.any { it.contains(bytes) }) return null
        val key = if (bytes.size == 4) {
            ip
        } else {
            bytes.take(8).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') } + "/64"
        }
        return Address(ip, key)
    }

    private fun isMappedIpv4(bytes: ByteArray): Boolean =
        (0 until 10).all { bytes[it] == 0.toByte() } && bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()

    /** Returns 4 or 16 bytes, or null when the text is not an address. */
    private fun parse(ip: String): ByteArray? = if (':' in ip) parseIpv6(ip) else parseIpv4(ip)

    private fun parseIpv4(ip: String): ByteArray? {
        val parts = ip.split('.')
        if (parts.size != 4 || parts.any { !ipv4Part.matches(it) || it.toInt() > 255 }) return null
        return ByteArray(4) { parts[it].toInt().toByte() }
    }

    private fun parseIpv6(ip: String): ByteArray? {
        val gap = ip.indexOf("::")
        if (gap >= 0 && ip.indexOf("::", gap + 1) >= 0) return null
        val head = groups(if (gap < 0) ip else ip.substring(0, gap), atEnd = gap < 0) ?: return null
        val tail = if (gap < 0) emptyList() else groups(ip.substring(gap + 2), atEnd = true) ?: return null
        val count = head.size + tail.size
        if (if (gap < 0) count != 8 else count > 7) return null
        val all = head + List(8 - count) { 0 } + tail
        return ByteArray(16) { i -> (all[i / 2] shr (if (i % 2 == 0) 8 else 0)).toByte() }
    }

    private fun groups(part: String, atEnd: Boolean): List<Int>? {
        if (part.isEmpty()) return emptyList()
        val tokens = part.split(':')
        val groups = mutableListOf<Int>()
        tokens.forEachIndexed { i, token ->
            if (atEnd && i == tokens.lastIndex && '.' in token) {
                val v4 = parseIpv4(token) ?: return null
                groups += ((v4[0].toInt() and 255) shl 8) or (v4[1].toInt() and 255)
                groups += ((v4[2].toInt() and 255) shl 8) or (v4[3].toInt() and 255)
            } else if (ipv6Group.matches(token)) {
                groups += token.toInt(16)
            } else {
                return null
            }
        }
        return groups
    }
}
