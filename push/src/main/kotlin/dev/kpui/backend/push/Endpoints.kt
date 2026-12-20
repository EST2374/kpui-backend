package dev.kpui.backend.push

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException

/**
 * Which push endpoints the server posts to. A device names its endpoint itself, so without
 * these rules any account could make the server send requests into the network it runs in
 * (server-side request forgery): only `https` URLs of hosts with public addresses pass, plus
 * the hosts the operator listed ([allowedHosts]), such as a distributor's server on the same
 * network.
 */
internal class Endpoints(allowedHosts: Set<String>) {
    private val allowedHosts = allowedHosts.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

    /**
     * What is wrong with [endpoint] as a device gave it, or null. Checks what the text says;
     * what its host name resolves to is checked by [blocked] when a message is sent.
     */
    fun problem(endpoint: String): String? {
        if (endpoint.length > MAX_LENGTH) return "must have at most $MAX_LENGTH characters"
        val uri = try {
            URI(endpoint)
        } catch (_: URISyntaxException) {
            return "must be a URL"
        }
        val host = uri.host?.lowercase()?.removeSurrounding("[", "]")
        if (!uri.isAbsolute || host.isNullOrEmpty()) return "must be a URL"
        // Credentials in a URL would end up in the database and the export; no push server needs them.
        if (uri.rawUserInfo != null) return "must not carry credentials"
        if (uri.rawFragment != null) return "must not have a fragment"
        if (host in allowedHosts) {
            return if (uri.scheme == "https" || uri.scheme == "http") null else "must be an http or https URL"
        }
        if (uri.scheme != "https") return "must be an https URL"
        literal(host)?.let { if (!isPublic(it)) return "must not point into a private network" }
        return null
    }

    /**
     * Whether a message to [endpoint] must not be sent because its host resolves to an address
     * that is not public. The HTTP client resolves the name again, but from the JVM's address
     * cache, which keeps an answer for 30 seconds: a name that changes its answer between the
     * check and the connection (DNS rebinding) gets the address checked here.
     */
    fun blocked(endpoint: URI): Boolean {
        val host = endpoint.host?.lowercase()?.removeSurrounding("[", "]") ?: return true
        if (host in allowedHosts) return false
        val addresses = try {
            InetAddress.getAllByName(host)
        } catch (_: java.net.UnknownHostException) {
            return true
        }
        return addresses.isEmpty() || addresses.any { !isPublic(it) }
    }

    /** The address [host] spells out, or null if it is a name. Never looks a name up. */
    private fun literal(host: String): InetAddress? {
        val looksLikeAddress = ':' in host || IPV4.matches(host)
        return if (looksLikeAddress) runCatching { InetAddress.getByName(host) }.getOrNull() else null
    }

    internal companion object {
        const val MAX_LENGTH = 2048
        private val IPV4 = Regex("^[0-9.]+$")

        /** Whether [address] is one on the internet, not of this host, its network or a special range. */
        fun isPublic(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress
            ) {
                return false
            }
            val bytes = address.address
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            return when (address) {
                is Inet4Address -> when {
                    b0 == 0 -> false // "this network"
                    b0 == 100 && b1 in 64..127 -> false // carrier-grade NAT (RFC 6598)
                    b0 == 192 && b1 == 0 && (bytes[2].toInt() and 0xFF) == 0 -> false // protocol assignments
                    b0 == 198 && b1 in 18..19 -> false // benchmarking
                    b0 >= 240 -> false // reserved and broadcast
                    else -> true
                }
                is Inet6Address -> when {
                    b0 and 0xFE == 0xFC -> false // unique local (fc00::/7)
                    b0 == 0xFE && b1 and 0xC0 == 0xC0 -> false // site-local, deprecated (fec0::/10)
                    // Addresses that embed an IPv4 one and are routed to it: 6to4 and NAT64.
                    b0 == 0x20 && b1 == 0x02 -> isPublic(InetAddress.getByAddress(bytes.copyOfRange(2, 6)))
                    b0 == 0x00 && b1 == 0x64 && bytes[2] == 0xFF.toByte() && bytes[3] == 0x9B.toByte() ->
                        isPublic(InetAddress.getByAddress(bytes.copyOfRange(12, 16)))
                    else -> true
                }
                else -> false
            }
        }
    }
}
