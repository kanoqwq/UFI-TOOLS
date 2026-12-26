package com.minikano.f50_sms.modules.auth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossOriginTest {
    @Test
    fun ownPageAndNonBrowserClientsAreAllowed() {
        listOf(
            null to "192.168.0.1:2333",
            "" to "192.168.0.1:2333",
            "http://192.168.0.1:2333" to "192.168.0.1:2333",
            "http://UFI.example.com" to "ufi.example.com:80",
            "https://ufi.example.com" to "ufi.example.com",
            "http://[fe80::1]:2333" to "[fe80::1]:2333"
        ).forEach { (origin, host) -> assertFalse("$origin $host", KanoAuth.isCrossOrigin(origin, host)) }
    }

    @Test
    fun otherSitesAreRejected() {
        listOf(
            "http://other.example.com" to "192.168.0.1:2333",
            "http://192.168.0.1" to "192.168.0.1:2333",
            "http://192.168.0.1:8080" to "192.168.0.1:2333",
            "https://192.168.0.1:2333.example.com" to "192.168.0.1:2333",
            "null" to "192.168.0.1:2333",
            "http://192.168.0.1:2333" to null
        ).forEach { (origin, host) -> assertTrue("$origin $host", KanoAuth.isCrossOrigin(origin, host)) }
    }
}
