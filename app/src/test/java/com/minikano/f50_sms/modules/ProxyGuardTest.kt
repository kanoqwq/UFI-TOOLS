package com.minikano.f50_sms.modules

import com.minikano.f50_sms.modules.at.LocalNetwork
import com.minikano.f50_sms.modules.at.buildProxyHeaders
import com.minikano.f50_sms.modules.at.isDocumentRequest
import com.minikano.f50_sms.modules.at.isForbiddenAddress
import com.minikano.f50_sms.modules.at.isForbiddenHost
import com.minikano.f50_sms.modules.at.nextRedirect
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class ProxyGuardTest {
    private val locals = listOf(
        LocalNetwork(InetAddress.getByName("203.0.113.7"), 24),
        LocalNetwork(InetAddress.getByName("2001:db8:1:2::1"), 64)
    )

    private fun forbidden(ip: String) = isForbiddenAddress(InetAddress.getByName(ip), locals)

    @Test
    fun internalAddressesAreForbidden() {
        listOf(
            "0.0.0.0", "0.1.2.3", "10.1.2.3", "127.0.0.1", "169.254.1.1", "172.16.0.1", "192.168.0.1",
            "100.64.0.1", "100.127.255.255", "192.0.0.4", "224.0.0.1", "255.255.255.255",
            "::", "::1", "fe80::1", "fc00::1", "fd12:3456::1", "ff02::1",
            "::ffff:192.168.0.1", "::127.0.0.1", "64:ff9b::c0a8:1", "2002:c0a8:1::1",
            "203.0.113.7", "2001:db8:1:2::1", "2001:db8:1:2:aaaa::5"
        ).forEach { assertTrue(it, forbidden(it)) }
    }

    @Test
    fun publicAddressesAreAllowed() {
        listOf(
            "1.1.1.1", "100.63.255.255", "100.128.0.1", "172.32.0.1", "203.0.113.8",
            "198.18.0.5", // fake-ip of proxy apps
            "2606:4700::1111", "2001:db8:1:3::1", "64:ff9b::101:101"
        ).forEach { assertFalse(it, forbidden(it)) }
    }

    @Test
    fun forbiddenHostCoversNumericAndTrailingDotForms() {
        listOf(
            "http://127.0.0.1:8080/", "http://2130706433/", "http://[::1]/",
            "http://ufi.ztedevice.com/", "http://UFI.ztedevice.com./"
        ).forEach { assertTrue(it, isForbiddenHost(it.toHttpUrl())) }
        assertFalse(isForbiddenHost("http://1.1.1.1/".toHttpUrl()))
    }

    @Test
    fun onlyExplicitHeadersReachTheTarget() {
        val result = buildProxyHeaders(
            mapOf(
                "Cookie" to listOf("vendor=1"),
                "Authorization" to listOf("login-token"),
                "Kano-T" to listOf("1"),
                "kano-sign" to listOf("2"),
                "User-Agent" to listOf("ua"),
                "Kano-Authorization" to listOf("Bearer x"),
                "kano-cookie" to listOf("site=1")
            ).entries
        )
        assertEquals("site=1", result.headers["Cookie"])
        assertEquals("Bearer x", result.headers["Authorization"])
        assertEquals("ua", result.headers["User-Agent"])
        assertEquals(3, result.headers.size)
        assertEquals(setOf("Cookie", "Authorization"), result.privateNames)
    }

    @Test
    fun loginHeadersNeverReachTheTarget() {
        listOf("authorization" to "Authorization", "kano-t" to "Kano-T", "KANO-SIGN" to "kano-sign").forEach { (a, b) ->
            listOf(a, b).forEach { name ->
                val result = buildProxyHeaders(mapOf(name to listOf("secret"), "Accept" to listOf("*/*")).entries)
                assertEquals(name, setOf("Accept"), result.headers.names())
                assertTrue(name, result.privateNames.isEmpty())
            }
        }
    }

    @Test
    fun onlyPageNavigationGetsRewrittenHtml() {
        assertTrue(isDocumentRequest("text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"))
        listOf(null, "", "*/*", "application/json").forEach { assertFalse(isDocumentRequest(it)) }
    }

    @Test
    fun redirectDropsPrivateHeadersOnlyWhenOriginChanges() {
        val names = setOf("Cookie", "X-Api-Key")
        val request = Request.Builder().url("https://a.example/x")
            .header("Cookie", "s=1").header("X-Api-Key", "k").header("Accept", "*/*").build()

        val same = nextRedirect(request, 302, "/y", names)!!
        assertEquals("s=1", same.header("Cookie"))

        listOf("https://b.example/", "http://a.example/y", "https://a.example:444/").forEach {
            val other = nextRedirect(request, 302, it, names)!!
            assertNull(it, other.header("Cookie"))
            assertNull(it, other.header("X-Api-Key"))
            assertEquals("*/*", other.header("Accept"))
        }
    }

    @Test
    fun redirectMethodFollowsHttpRules() {
        val post = Request.Builder().url("https://a.example/x").post("d".toRequestBody()).build()
        assertEquals("GET", nextRedirect(post, 302, "/y", emptySet())!!.method)
        assertEquals("POST", nextRedirect(post, 307, "/y", emptySet())!!.method)
        assertNull(nextRedirect(post, 200, "/y", emptySet()))
        assertNull(nextRedirect(post, 302, null, emptySet()))
        assertNull(nextRedirect(post, 302, "file:///etc/hosts", emptySet()))
    }
}
