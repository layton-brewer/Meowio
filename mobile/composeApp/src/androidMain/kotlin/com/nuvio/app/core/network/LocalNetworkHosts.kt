package com.nuvio.app.core.network

import java.net.Inet6Address
import java.net.InetAddress

/**
 * Hosts on the user's own network (or the device itself). Self-hosted servers there often use
 * self-signed certificates, so certificate checks may be relaxed for them, and only for them:
 * relaxing them for public hosts would let anyone on the network path read or change the traffic,
 * including add-on URLs and tokens.
 *
 * Decided from the name or address literal alone; never triggers a DNS lookup.
 */
object LocalNetworkHosts {
    private val ipv4Literal = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val localSuffixes = listOf(".local", ".lan", ".home", ".home.arpa", ".internal", ".localdomain")

    fun isLocal(host: String): Boolean {
        val name = host.trim().trim('[', ']').trimEnd('.').lowercase()
        if (name.isEmpty()) return false
        if (name == "localhost" || localSuffixes.any { name.endsWith(it) }) return true
        val isLiteral = ipv4Literal.matches(name) || name.contains(':')
        // A single-label name ("nas", "plex") only resolves on the local network.
        if (!isLiteral) return !name.contains('.')
        val address = runCatching { InetAddress.getByName(name) }.getOrNull() ?: return false
        if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) return true
        val bytes = address.address
        if (address is Inet6Address) {
            // Unique local addresses, fc00::/7.
            return (bytes[0].toInt() and 0xFE) == 0xFC
        }
        // Carrier-grade NAT range 100.64.0.0/10, used by Tailscale and similar private networks.
        return (bytes[0].toInt() and 0xFF) == 100 && (bytes[1].toInt() and 0xC0) == 64
    }
}
