package com.minikano.f50_sms.utils

import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentCharset
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.IOException

// Default limit for small request bodies such as JSON
const val MAX_TEXT_BODY_BYTES = 5 * 1024 * 1024

class BodyTooLargeException(val actualBytes: Long, val maxBytes: Int) :
    IOException("内容超出大小限制: ${maxBytes / 1024}KB")

// Checks the size while reading and stops at the limit, so the whole body is never loaded first
suspend fun ByteReadChannel.readBytesLimited(maxBytes: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    while (true) {
        val count = readAvailable(buffer)
        if (count < 0) break
        val total = output.size().toLong() + count
        if (total > maxBytes) throw BodyTooLargeException(total, maxBytes)
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

suspend fun ApplicationCall.receiveBytesLimited(maxBytes: Int): ByteArray {
    val declared = request.contentLength()
    if (declared != null && declared > maxBytes) throw BodyTooLargeException(declared, maxBytes)
    return receiveChannel().readBytesLimited(maxBytes)
}

suspend fun ApplicationCall.receiveTextLimited(maxBytes: Int = MAX_TEXT_BODY_BYTES): String {
    return String(receiveBytesLimited(maxBytes), request.contentCharset() ?: Charsets.UTF_8)
}

// Whether the body exceeds the limit (buffers at most maxBytes + 1 bytes)
fun ResponseBody.isLargerThan(maxBytes: Int): Boolean = source().request(maxBytes + 1L)

fun ResponseBody.stringLimited(maxBytes: Int = MAX_TEXT_BODY_BYTES): String {
    if (isLargerThan(maxBytes)) throw BodyTooLargeException(source().buffer.size, maxBytes)
    return string()
}
