package com.minikano.f50_sms.utils

import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LimitedBodyTest {
    @Test
    fun bodyUpToTheLimitIsAccepted() = runBlocking {
        assertEquals(20_000, ByteReadChannel(ByteArray(20_000)).readBytesLimited(20_000).size)
        assertEquals(0, ByteReadChannel(ByteArray(0)).readBytesLimited(10).size)
        assertEquals("abc", "abc".toResponseBody().stringLimited(3))
    }

    @Test
    fun largerBodyIsRejected() {
        assertThrows(BodyTooLargeException::class.java) {
            runBlocking { ByteReadChannel(ByteArray(20_001)).readBytesLimited(20_000) }
        }
        assertThrows(BodyTooLargeException::class.java) { "abcd".toResponseBody().stringLimited(3) }
    }
}
