package com.minikano.f50_sms.modules.speedtest

import android.content.Context
import com.minikano.f50_sms.utils.IPManager
import com.minikano.f50_sms.utils.KanoUtils
import com.minikano.f50_sms.utils.ShellKano
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

object SpeedTestCache {
    val buffer = ByteArray(8 * 1024 * 1024).apply {
        java.security.SecureRandom().nextBytes(this)
    }
}

val speedTestLimiter = Semaphore(3)

private const val IPERF3_TIMEOUT_SEC = 120
private val iperf3Mutex = Mutex()

// One-shot iperf3 server: exits after one test (-1) or on timeout. Returns whether it started.
private fun startIperf3Once(context: Context, host: String): Boolean {
    ShellKano.killProcessByName("iperf3")
    val runner = Thread {
        ShellKano.executeShellFromAssetsSubfolderWithArgs(
            context,
            "shell/iperf3",
            "-s", "-1", "-B", host,
            timeoutMs = IPERF3_TIMEOUT_SEC * 1000L
        )
    }
    runner.start()
    runner.join(500) // If it fails to start, the process exits right away
    return runner.isAlive
}

fun Route.speedTestModule(context: Context) {
    //测速
    get("/api/speedtest") {
        if (!speedTestLimiter.tryAcquire()) {
            call.respond(HttpStatusCode.TooManyRequests, "测速请求过多，请稍后再试")
            return@get
        }
        try {
            val parms = call.request.queryParameters
            val totalChunks = KanoUtils.getChunkCount(parms["ckSize"]).coerceIn(1, 1024)
            val enableCors = parms.contains("cors")
            val buffer = SpeedTestCache.buffer

            if (enableCors) {
                call.response.headers.append("Access-Control-Allow-Origin", "*")
                call.response.headers.append("Access-Control-Allow-Methods", "GET, POST")
            }

            val contentLength = buffer.size.toLong() * totalChunks

            call.response.headers.append(
                HttpHeaders.ContentLength,
                contentLength.toString()
            )

            call.response.headers.append(
                HttpHeaders.ContentDisposition,
                "attachment; filename=random.dat"
            )
            call.response.headers.append(
                HttpHeaders.CacheControl,
                "no-store"
            )
            call.response.headers.append(HttpHeaders.Pragma, "no-cache")

            call.respondBytesWriter(
                contentType = ContentType.Application.OctetStream
            ) {
                var i = 0
                while (i < totalChunks) {
                    writeFully(buffer)
                    i++
                }
            }
        } finally {
            speedTestLimiter.release()
        }
    }

    // Start iperf3 on demand, bound to the LAN gateway address only
    post("/api/iperf3") {
        val host = withContext(Dispatchers.IO) { IPManager.getHotspotGatewayIp(null) }
        val started = host != null && iperf3Mutex.withLock {
            withContext(Dispatchers.IO) { startIperf3Once(context, host) }
        }
        if (started) {
            call.respondText(
                """{"result":"success","host":"$host","port":5201,"timeout":$IPERF3_TIMEOUT_SEC}""",
                ContentType.Application.Json
            )
        } else {
            call.respondText(
                """{"error":"iperf3启动失败"}""",
                ContentType.Application.Json,
                HttpStatusCode.InternalServerError
            )
        }
    }
}