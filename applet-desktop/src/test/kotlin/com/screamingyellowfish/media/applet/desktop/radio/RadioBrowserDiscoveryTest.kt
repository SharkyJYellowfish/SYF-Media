/**
 * Direct tests of the pure helpers on [com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserDiscovery].
 *
 * Purpose: check address-like classification, name preference, the empty-address fallback,
 * the bootstrap list, and SRV target parsing.
 *
 * Role: calls those functions with literal strings. [com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserDiscovery.lookupSrvNames]
 * is not called, so this file opens no JNDI context.
 *
 * Collaborators: [com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserDiscovery.AddressNames]
 * and [com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserDiscovery.RoundRobinHost].
 *
 * Threading: every assertion runs on the JUnit thread. The functions under test store no state.
 */
package com.screamingyellowfish.media.applet.desktop.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Name-filter, bootstrap, and SRV-parse cases. The default constructor has no setup.
 */
class RadioBrowserDiscoveryTest {
    /**
     * [RadioBrowserDiscovery.hostnameFor] returns the canonical name when it is not address-like.
     *
     * Inputs are ip `188.68.62.16`, host name `all.api.radio-browser.info`, and canonical name
     * `de1.api.radio-browser.info`. The assertion is the canonical name. No DNS query runs.
     * The ip argument is supplied and is not needed for this assertion.
     */
    @Test
    fun reverseLookupHostnameWinsOverRoundRobinName() {
        val keep = RadioBrowserDiscovery.hostnameFor(
            ip = "188.68.62.16",
            hostName = "all.api.radio-browser.info",
            canonicalHostName = "de1.api.radio-browser.info",
        )
        assertEquals("de1.api.radio-browser.info", keep)
    }

    /**
     * [RadioBrowserDiscovery.hostnameFor] returns the host name when the canonical string is an address.
     *
     * Inputs are ip `188.68.62.16`, host name `all.api.radio-browser.info`, and canonical name
     * `188.68.62.16`. The assertion is `all.api.radio-browser.info`.
     */
    @Test
    fun roundRobinNameIsKeptWhenReverseLookupReturnsTheIp() {
        val keep = RadioBrowserDiscovery.hostnameFor(
            ip = "188.68.62.16",
            hostName = "all.api.radio-browser.info",
            canonicalHostName = "188.68.62.16",
        )
        assertEquals("all.api.radio-browser.info", keep)
    }

    /**
     * [RadioBrowserDiscovery.looksLikeAddress] is true for a dotted IPv4 literal and for a string
     * containing `:`, and false for `nl1.api.radio-browser.info`.
     */
    @Test
    fun ipv6AndDottedIpsAreNotTlsHostnames() {
        assertTrue(RadioBrowserDiscovery.looksLikeAddress("188.68.62.16"))
        assertTrue(RadioBrowserDiscovery.looksLikeAddress("2a03:4000:6:8077::1"))
        assertFalse(RadioBrowserDiscovery.looksLikeAddress("nl1.api.radio-browser.info"))
    }

    /**
     * [RadioBrowserDiscovery.hostnamesFrom] returns only [RadioBrowserDiscovery.RoundRobinHost]
     * when every supplied name looks like an address and the list is non-empty.
     *
     * The fixture is two [RadioBrowserDiscovery.AddressNames] rows whose ip, host name, and
     * canonical name are all the same dotted address: `188.68.62.16` and `95.179.139.106`.
     */
    @Test
    fun emptyReverseLookupsFallBackToRoundRobinWhenAddressesExist() {
        val names = RadioBrowserDiscovery.hostnamesFrom(
            listOf(
                RadioBrowserDiscovery.AddressNames("188.68.62.16", "188.68.62.16", "188.68.62.16"),
                RadioBrowserDiscovery.AddressNames("95.179.139.106", "95.179.139.106", "95.179.139.106"),
            ),
        )
        assertEquals(listOf(RadioBrowserDiscovery.RoundRobinHost), names)
    }

    /**
     * [RadioBrowserDiscovery.hostnamesFrom] of an empty list is empty.
     * [RadioBrowserDiscovery.RoundRobinHost] is not inserted for that input.
     */
    @Test
    fun noAddressesMeansNoFallbackHost() {
        assertTrue(RadioBrowserDiscovery.hostnamesFrom(emptyList()).isEmpty())
    }

    /**
     * [RadioBrowserDiscovery.bootstrapHosts] equals a one-element list of
     * [RadioBrowserDiscovery.RoundRobinHost].
     */
    @Test
    fun bootstrapIsConfiguredRoundRobinNotDiscovery() {
        assertEquals(listOf(RadioBrowserDiscovery.RoundRobinHost), RadioBrowserDiscovery.bootstrapHosts())
    }

    /**
     * [RadioBrowserDiscovery.parseSrvTarget] keeps the last token as a lowercase host and drops an address.
     *
     * `0 0 443 de1.api.radio-browser.info.` equals `de1.api.radio-browser.info` after the trailing
     * dot is removed. `1 1 443 nl1.api.radio-browser.info` equals `nl1.api.radio-browser.info`.
     * `0 0 443 188.68.62.16` equals null. Priority, weight, and port are not part of the expected text.
     */
    @Test
    fun srvRecordsYieldTlsHostnamesWithoutAddresses() {
        assertEquals(
            "de1.api.radio-browser.info",
            RadioBrowserDiscovery.parseSrvTarget("0 0 443 de1.api.radio-browser.info."),
        )
        assertEquals(
            "nl1.api.radio-browser.info",
            RadioBrowserDiscovery.parseSrvTarget("1 1 443 nl1.api.radio-browser.info"),
        )
        assertEquals(null, RadioBrowserDiscovery.parseSrvTarget("0 0 443 188.68.62.16"))
    }
}
