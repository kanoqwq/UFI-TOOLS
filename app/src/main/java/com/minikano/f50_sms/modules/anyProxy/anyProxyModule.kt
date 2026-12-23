package com.minikano.f50_sms.modules.at

import android.content.Context
import com.minikano.f50_sms.modules.BASE_TAG
import com.minikano.f50_sms.utils.BodyTooLargeException
import com.minikano.f50_sms.utils.KanoLog
import com.minikano.f50_sms.utils.MAX_TEXT_BODY_BYTES
import com.minikano.f50_sms.utils.isLargerThan
import com.minikano.f50_sms.utils.receiveBytesLimited
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.http.*
import io.ktor.server.routing.Route
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

val unsafeHeaderNames = setOf(
    "connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailers",
    "transfer-encoding", "upgrade", "host", "content-length", "expect",
    "referer", "origin", "sec-fetch-site", "sec-fetch-mode", "sec-fetch-dest", "sec-fetch-user",
    "sec-ch-ua", "sec-ch-ua-mobile", "sec-ch-ua-platform", "via", "x-forwarded-for",
    "x-forwarded-proto", "x-real-ip", "authorization", "content-security-policy",
    "content-security-policy-report-only", "clear-site-data",
    "cookie", "x-content-type-options", "x-frame-options", "referrer-policy",
    "service-worker-allowed", "refresh"
)

// The proxied request body is read fully into memory, so it needs a limit
private const val MAX_PROXY_BODY_BYTES = 20 * 1024 * 1024

private val proxyHttpClient: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(8, TimeUnit.SECONDS)
    .writeTimeout(8, TimeUnit.SECONDS)
    .callTimeout(30, TimeUnit.SECONDS)
    .retryOnConnectionFailure(false)
    .followRedirects(false) // executeGuarded checks and follows each redirect
    .followSslRedirects(false)
    .dns(GuardedDns)
    .connectionPool(ConnectionPool(8, 2, TimeUnit.MINUTES))
    .dispatcher(Dispatcher().apply {
        maxRequests = 32
        maxRequestsPerHost = 8
    })
    .addInterceptor { chain ->
        val request = chain.request().newBuilder()
            .removeHeader("Accept-Encoding")
            .addHeader("Accept-Encoding", "identity")
            .build()
        chain.proceed(request)
    }
    .build()


fun isSafeHeader(header: String): Boolean {
    return header.lowercase() !in unsafeHeaderNames
}

val forbiddenDomains = listOf(
    "ufi.ztedevice.com"
)

fun Route.anyProxyModule(context: Context) {
    val TAG = "[$BASE_TAG]_anyProxyModule"

    route("/api/proxy/{...}") {
        handle {
            val rawPath = call.request.uri.removePrefix("/api/proxy/")
            val targetUrl = rawPath.removePrefix("--")

            val target = targetUrl.toHttpUrlOrNull()
            if (target == null || isForbiddenHost(target)) {
                call.respond(HttpStatusCode.Forbidden, "Access to target address is not allowed.")
                return@handle
            }

            val method = call.request.httpMethod.value

            val okHttpClient = proxyHttpClient

            // 构建请求体（如果有）
            val requestBody = if (call.request.httpMethod in listOf(
                    HttpMethod.Post, HttpMethod.Put, HttpMethod.Patch
                )
            ) {
                val bodyBytes = try {
                    call.receiveBytesLimited(MAX_PROXY_BODY_BYTES)
                } catch (e: BodyTooLargeException) {
                    call.respond(HttpStatusCode.PayloadTooLarge, "Request body too large")
                    return@handle
                }
                bodyBytes.toRequestBody(call.request.contentType()?.toString()?.toMediaTypeOrNull())
            } else null

            // 构建请求头
            val proxyHeaders = buildProxyHeaders(call.request.headers.entries())
            KanoLog.d(TAG, "代理请求头已去掉 kano- 前缀：${proxyHeaders.privateNames}")

            val request = Request.Builder()
                .url(target)
                .method(method, requestBody)
                .headers(proxyHeaders.headers)
                .build()

            try {
                val response = executeGuarded(okHttpClient, request, proxyHeaders.privateNames)
                val responseBody = response.body
                val statusCode = response.code
                val contentType = responseBody?.contentType()?.toString()?.let { ContentType.parse(it) }

                // 处理响应头
                response.headers.names().forEach { name ->
                    val lowerName = name.lowercase()
                    val values = response.headers.values(name)

                    if (lowerName == "set-cookie") {
                        values.forEach { rawCookie ->
                            call.response.headers.append("Kano-SetCk", rawCookie)
                            call.response.headers.append("Kano-Set-Cookie", rawCookie)
                        }
                    } else if (isSafeHeader(name) && !lowerName.startsWith("kano-")) {
                        // UFI-TOOLS uses kano- response headers itself, so the target site must not set them
                        values.forEach { value ->
                            call.response.headers.append(name, value)
                        }
                    }
                }

                // Proxied content shares the origin of the admin page. Keep its scripts from
                // running with the identity of that page.
                call.response.headers.append("Content-Security-Policy", "sandbox")

                val origin = call.request.header("Origin") ?: "*"
                if (origin != "*") {
                    call.response.headers.append("Access-Control-Allow-Origin", origin)
                    call.response.headers.append("Access-Control-Allow-Credentials", "true")
                    call.response.headers.append("Access-Control-Expose-Headers", "Kano-SetCk")
                }

                if (responseBody != null) {
                    // Rewrite only when the browser opens the page directly. Responses to fetch and
                    // HTML that is compressed or too large are streamed unchanged.
                    if (contentType?.match(ContentType.Text.Html) == true &&
                        isDocumentRequest(call.request.header("Accept")) &&
                        response.header("Content-Encoding") == null &&
                        !responseBody.isLargerThan(MAX_TEXT_BODY_BYTES)
                    ) {
                        // HTML 模式，替换资源路径
                        call.response.headers.append("Vary", "Accept")
                        val html = responseBody.string()
                        val baseUrl = targetUrl.substringBeforeLast("/").substringBefore("?")
                        val proxyPrefix = "/api/proxy/--$baseUrl"
                        val rewrittenHtml = html.replace("""(src|href)\s*=\s*["']/(.*?)["']""".toRegex()) {
                            val attr = it.groupValues[1]
                            val path = it.groupValues[2]
                            """$attr="$proxyPrefix/$path""""
                        }
                        call.respondText(rewrittenHtml, contentType, HttpStatusCode.fromValue(statusCode))
                    } else {
                        // 非 HTML，使用流式响应
                        call.respondOutputStream(contentType, HttpStatusCode.fromValue(statusCode)) {
                            responseBody.byteStream().use { input ->
                                input.copyTo(this)
                            }
                        }
                    }
                } else {
                    call.respond(HttpStatusCode.BadGateway, "Empty response body")
                }
            } catch (e: ForbiddenTargetException) {
                call.respond(HttpStatusCode.Forbidden, "Access to target address is not allowed.")
            } catch (e: Exception) {
                call.respond(HttpStatusCode.BadGateway, "Proxy error: ${e.message}")
            }
        }
    }
}