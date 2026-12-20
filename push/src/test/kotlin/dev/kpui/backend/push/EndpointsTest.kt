package dev.kpui.backend.push

import java.net.InetAddress
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EndpointsTest {
    private val endpoints = Endpoints(setOf("ntfy", " Push.Home.Lan "))

    @Test
    fun onlyHttpsUrlsOfPublicHostsPass() {
        assertNull(endpoints.problem("https://ntfy.example.org/upAbCdEf123?up=1"))
        assertNull(endpoints.problem("https://203.0.113.7:8443/push/abc"))
        assertNull(endpoints.problem("https://[2001:db8::1]/push"))
        for (bad in listOf(
            "http://ntfy.example.org/up1", // not https
            "ftp://ntfy.example.org/up1",
            "ntfy.example.org/up1", // no scheme
            "https:///up1", // no host
            "not a url",
            "https://user:secret@ntfy.example.org/up1", // credentials
            "https://ntfy.example.org/up1#fragment",
            "https://ntfy.example.org/" + "a".repeat(2048), // too long
        )) {
            assertNotNull(endpoints.problem(bad), bad)
        }
    }

    @Test
    fun addressesInPrivateNetworksAreRefused() {
        for (private in listOf(
            "https://127.0.0.1/up", "https://10.1.2.3/up", "https://172.16.0.1/up", "https://192.168.1.10/up",
            "https://169.254.169.254/latest/meta-data", "https://100.64.0.1/up", "https://0.0.0.0/up", "https://255.255.255.255/up",
            "https://[::1]/up", "https://[fd00::1]/up", "https://[fe80::1]/up", "https://[::ffff:10.0.0.1]/up",
            "https://[64:ff9b::a00:1]/up", "https://[2002:a00:1::]/up",
        )) {
            assertEquals("must not point into a private network", endpoints.problem(private), private)
            assertTrue(endpoints.blocked(URI(private)), private)
        }
        // Other spellings of an address are no URL at all to the JDK, so they never get this far.
        for (odd in listOf("https://127.1/up", "https://2130706433/up", "https://0x7f.0.0.1/up")) {
            assertNotNull(endpoints.problem(odd), odd)
            assertTrue(endpoints.blocked(URI(odd)), odd)
        }
    }

    @Test
    fun theOperatorsHostsMayBePrivateAndPlainHttp() {
        assertNull(endpoints.problem("http://ntfy/upAbCdEf123"))
        assertNull(endpoints.problem("https://push.home.lan/up"))
        assertNull(endpoints.problem("http://PUSH.home.lan:8080/up"))
        assertFalse(endpoints.blocked(URI("http://ntfy/upAbCdEf123")), "not looked up at all")
        assertNotNull(endpoints.problem("ftp://ntfy/up"))
        assertNotNull(endpoints.problem("http://ntfy.example.org/up"), "only the listed name")
    }

    @Test
    fun aNameThatResolvesIntoAPrivateNetworkIsBlockedWhenSending() {
        // Passes as text (a name is not looked up when a device registers it) ...
        assertNull(endpoints.problem("https://localhost/up"))
        // ... and is stopped before the request: localhost resolves to the loopback address.
        assertTrue(endpoints.blocked(URI("https://localhost/up")))
        assertTrue(endpoints.blocked(URI("https://kpui-no-such-host.invalid/up")), "a name that does not resolve")
        assertFalse(endpoints.blocked(URI("https://203.0.113.7/up")))
    }

    @Test
    fun publicAndSpecialAddressesAreToldApart() {
        fun public(text: String) = Endpoints.isPublic(InetAddress.getByName(text))
        assertTrue(public("203.0.113.7"))
        assertTrue(public("100.63.255.255"))
        assertTrue(public("2001:db8::1"))
        assertTrue(public("2002:cb00:7107::"), "6to4 of a public address")
        for (special in listOf("0.1.2.3", "100.127.0.1", "192.0.0.8", "198.18.0.1", "198.19.255.255", "224.0.0.1", "240.0.0.1", "fc00::1", "fec0::1", "ff02::1")) {
            assertFalse(public(special), special)
        }
    }
}
