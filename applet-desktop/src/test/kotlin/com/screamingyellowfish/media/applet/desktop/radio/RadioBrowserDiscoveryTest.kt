package com.screamingyellowfish.media.applet.desktop.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioBrowserDiscoveryTest {
    @Test
    fun reverseLookupHostnameWinsOverRoundRobinName() {
        val keep = RadioBrowserDiscovery.hostnameFor(
            ip = "188.68.62.16",
            hostName = "all.api.radio-browser.info",
            canonicalHostName = "de1.api.radio-browser.info",
        )
        assertEquals("de1.api.radio-browser.info", keep)
    }

    @Test
    fun roundRobinNameIsKeptWhenReverseLookupReturnsTheIp() {
        val keep = RadioBrowserDiscovery.hostnameFor(
            ip = "188.68.62.16",
            hostName = "all.api.radio-browser.info",
            canonicalHostName = "188.68.62.16",
        )
        assertEquals("all.api.radio-browser.info", keep)
    }

    @Test
    fun ipv6AndDottedIpsAreNotTlsHostnames() {
        assertTrue(RadioBrowserDiscovery.looksLikeAddress("188.68.62.16"))
        assertTrue(RadioBrowserDiscovery.looksLikeAddress("2a03:4000:6:8077::1"))
        assertFalse(RadioBrowserDiscovery.looksLikeAddress("nl1.api.radio-browser.info"))
    }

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

    @Test
    fun noAddressesMeansNoFallbackHost() {
        assertTrue(RadioBrowserDiscovery.hostnamesFrom(emptyList()).isEmpty())
    }

    @Test
    fun bootstrapIsConfiguredRoundRobinNotDiscovery() {
        assertEquals(listOf(RadioBrowserDiscovery.RoundRobinHost), RadioBrowserDiscovery.bootstrapHosts())
    }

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
