package com.screamingyellowfish.media.applet.desktop.radio

import javax.naming.directory.InitialDirContext

/**
 * Documented Radio Browser server selection (api.radio-browser.info):
 * DNS of all.api.radio-browser.info plus optional reverse lookup, or SRV
 * `_api._tcp.radio-browser.info` which yields TLS hostnames without PTR.
 *
 * The round-robin name is a bootstrap candidate only. It is not a successful
 * discovery result. Reverse lookup stays off the first-results path.
 */
internal object RadioBrowserDiscovery {
    const val RoundRobinHost = "all.api.radio-browser.info"
    const val SrvName = "_api._tcp.radio-browser.info"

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

    /** Configured bootstrap hostname. Do not treat this list as resolved discovery. */
    fun bootstrapHosts(): List<String> {
        return listOf(RoundRobinHost)
    }

    fun parseSrvTarget(record: String): String? {
        val parts = record.trim().split(Regex("\\s+"))
        val raw = parts.lastOrNull()?.trimEnd('.') ?: return null
        if (raw.isEmpty() || looksLikeAddress(raw)) {
            return null
        }
        return raw.lowercase()
    }

    /**
     * SRV lookup only. Does not call reverse DNS. Failures return empty so the
     * caller can bootstrap without caching this result as success.
     */
    fun lookupSrvNames(): List<String> {
        val env = HashtableCompat.dns()
        val context = InitialDirContext(env)
        try {
            val attrs = context.getAttributes(SrvName, arrayOf("SRV"))
            val attr = attrs.get("SRV") ?: return emptyList()
            val names = LinkedHashSet<String>()
            for (index in 0 until attr.size()) {
                val keep = parseSrvTarget(attr.get(index).toString())
                if (keep != null) {
                    names += keep
                }
            }
            return names.toList()
        } finally {
            context.close()
        }
    }
}

/** Isolates Hashtable construction for the JNDI DNS context. */
private object HashtableCompat {
    fun dns(): java.util.Hashtable<String, String> {
        val env = java.util.Hashtable<String, String>()
        env["java.naming.factory.initial"] = "com.sun.jndi.dns.DnsContextFactory"
        env["java.naming.provider.url"] = "dns:"
        return env
    }
}
