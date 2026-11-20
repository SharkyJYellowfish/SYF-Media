package com.screamingyellowfish.media.applet.desktop.radio

/**
 * Client-side Radio Browser server selection from the documented DNS procedure:
 * resolve all.api.radio-browser.info, reverse-lookup each address, use hostnames.
 * Reverse lookup often returns the IP on Windows; those are not TLS names and
 * must not wipe a successful A/AAAA result.
 */
internal object RadioBrowserDiscovery {
    const val RoundRobinHost = "all.api.radio-browser.info"
    const val DnsAttempts = 3
    const val DnsRetryWaitMs = 150L

    data class AddressNames(
        val ip: String,
        val hostName: String,
        val canonicalHostName: String,
    )

    fun looksLikeAddress(name: String): Boolean {
        if (name.isBlank()) {
            return true
        }
        if (name.any { it == ':' }) {
            return true
        }
        return name.all { it.isDigit() || it == '.' }
    }

    /**
     * Prefer a reverse-lookup hostname for per-mirror certificates. If PTR
     * failed, keep the original lookup name (the round-robin host).
     */
    fun hostnameFor(ip: String, hostName: String, canonicalHostName: String): String? {
        if (!looksLikeAddress(canonicalHostName)) {
            return canonicalHostName
        }
        if (!looksLikeAddress(hostName)) {
            return hostName
        }
        return null
    }

    fun hostnamesFrom(addresses: List<AddressNames>): List<String> {
        val names = LinkedHashSet<String>()
        for (address in addresses) {
            val keep = hostnameFor(address.ip, address.hostName, address.canonicalHostName)
            if (keep != null) {
                names += keep
            }
        }
        if (names.isEmpty() && addresses.isNotEmpty()) {
            names += RoundRobinHost
        }
        return names.toList()
    }
}
