/**
 * Host-name helpers for the Radio Browser directory.
 *
 * Purpose: expose the configured round-robin host, parse SRV targets into lowercase
 * DNS names, and query `_api._tcp.radio-browser.info` for those names.
 *
 * Role: [RadioBrowserDirectory] calls [lookupSrvNames] when its host caches are empty
 * and [bootstrapHosts] when that lookup returns nothing. [looksLikeAddress], [hostnameFor],
 * and [hostnamesFrom] are not called by [lookupSrvNames] or by [RadioBrowserDirectory].
 * Tests call them directly.
 *
 * Collaborators: [HashtableCompat] builds the JNDI environment. [javax.naming.directory.InitialDirContext]
 * performs the SRV query. [RadioBrowserDirectory] is the production caller of [lookupSrvNames]
 * and [bootstrapHosts].
 *
 * Threading: this object has no mutable fields and no lock. [lookupSrvNames] blocks on JNDI
 * and closes the context in `finally`. [RadioBrowserDirectory.selectHost] calls it while
 * holding the directory lock. The name-filter functions use only their arguments.
 */
package com.screamingyellowfish.media.applet.desktop.radio

import javax.naming.directory.InitialDirContext

/**
 * SRV lookup and round-robin bootstrap for Radio Browser.
 *
 * [lookupSrvNames] reads SRV targets and does not query A, AAAA, or PTR records.
 * [bootstrapHosts] returns [RoundRobinHost] and is not stored by this object.
 * [hostnameFor] prefers [AddressNames.canonicalHostName] when that string fails
 * [looksLikeAddress], otherwise [AddressNames.hostName] on the same test, otherwise null.
 * [hostnamesFrom] adds [RoundRobinHost] only when every supplied address yields null and
 * the address list itself is non-empty.
 *
 * @constructor Stateless holder. There is no instance state to initialize.
 */
internal object RadioBrowserDiscovery {
    /** Round-robin authority used by [bootstrapHosts] and by [hostnamesFrom] when no TLS name is kept. */
    const val RoundRobinHost = "all.api.radio-browser.info"

    /** DNS name passed to [javax.naming.directory.DirContext.getAttributes] for the SRV query. */
    const val SrvName = "_api._tcp.radio-browser.info"

    /**
     * Three strings describing one address. This class does not resolve them.
     *
     * @property ip Passed through by [hostnamesFrom] and not read by [hostnameFor].
     * @property hostName Second candidate. Returned when it fails [looksLikeAddress] and the canonical name does not.
     * @property canonicalHostName First candidate. Returned when it fails [looksLikeAddress].
     */
    data class AddressNames(
        /** Stored and passed to [hostnameFor]. [hostnameFor] does not read it. */
        val ip: String,
        /** Name tested after [canonicalHostName]. Returned when it fails [looksLikeAddress]. */
        val hostName: String,
        /** First name tested. Returned when it fails [looksLikeAddress]. */
        val canonicalHostName: String,
    )

    /**
     * Returns true when [name] is blank, contains `:`, or contains only digits and `.`.
     * A false result is the test [hostnameFor] and [parseSrvTarget] use before keeping a name.
     *
     * @param name Candidate host, address, or empty string.
     * @return True for blank text, any colon, or an all digit-and-dot string. False otherwise.
     */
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
     * Picks one non-address name from the two name fields.
     *
     * [canonicalHostName] is returned when [looksLikeAddress] is false for it. Otherwise
     * [hostName] is returned when [looksLikeAddress] is false for it. Otherwise the result is null.
     * [ip] is not read.
     *
     * @param ip Not read.
     * @param hostName Candidate returned only when [canonicalHostName] looks like an address and this does not.
     * @param canonicalHostName First candidate.
     * @return The first of those two names that fails [looksLikeAddress], or null when both pass it.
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

    /**
     * Maps [addresses] through [hostnameFor], keeping the first occurrence of each kept name.
     *
     * Order follows [addresses]. When every call returns null and [addresses] is non-empty,
     * the result is a one-element list of [RoundRobinHost]. An empty [addresses] list returns
     * an empty list and does not add [RoundRobinHost].
     *
     * @param addresses Caller-supplied rows. This function does not perform DNS.
     * @return Distinct kept names, or [RoundRobinHost] alone when the input is non-empty and nothing was kept.
     */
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

    /**
     * Configured bootstrap hostname. Do not treat this list as resolved discovery.
     *
     * @return A new list containing only [RoundRobinHost].
     */
    fun bootstrapHosts(): List<String> {
        return listOf(RoundRobinHost)
    }

    /**
     * Reads the last whitespace-separated token of an SRV record as a TLS hostname.
     *
     * The token is trimmed, then trailing `.` characters are removed. An empty token,
     * or one for which [looksLikeAddress] is true, returns null. Otherwise the token is
     * lowercased. Earlier tokens, including priority, weight, and port, are not returned.
     *
     * @param record One SRV attribute value, as returned by JNDI `toString`.
     * @return Lowercased target without trailing dots, or null when the target is missing or address-like.
     */
    fun parseSrvTarget(record: String): String? {
        val parts = record.trim().split(Regex("\\s+"))
        val raw = parts.lastOrNull()?.trimEnd('.') ?: return null
        if (raw.isEmpty() || looksLikeAddress(raw)) {
            return null
        }
        return raw.lowercase()
    }

    /**
     * Queries [SrvName] for SRV records and returns the parsed targets.
     *
     * Does not call reverse DNS. A missing `SRV` attribute returns an empty list.
     * Targets that [parseSrvTarget] rejects are omitted. The remaining names are
     * distinct and keep first-seen order. This function does not catch lookup failures:
     * exceptions from [InitialDirContext] or `getAttributes` propagate after the context
     * is closed. [RadioBrowserDirectory] treats a thrown [Exception] as no names and does
     * not cache that outcome.
     *
     * @return Parsed SRV targets, or an empty list when the attribute is absent or every target is rejected.
     * @throws javax.naming.NamingException when the provider fails the query. Other throwables from the provider also propagate.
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

/**
 * Isolates Hashtable construction for the JNDI DNS context.
 *
 * No stored state. [dns] is called by [RadioBrowserDiscovery.lookupSrvNames] on the lookup thread.
 */
private object HashtableCompat {
    /**
     * Builds a new JNDI environment for the Sun DNS provider.
     *
     * Sets `java.naming.factory.initial` to `com.sun.jndi.dns.DnsContextFactory` and
     * `java.naming.provider.url` to `dns:`.
     *
     * @return A new hashtable containing those two entries.
     */
    fun dns(): java.util.Hashtable<String, String> {
        val env = java.util.Hashtable<String, String>()
        env["java.naming.factory.initial"] = "com.sun.jndi.dns.DnsContextFactory"
        env["java.naming.provider.url"] = "dns:"
        return env
    }
}
