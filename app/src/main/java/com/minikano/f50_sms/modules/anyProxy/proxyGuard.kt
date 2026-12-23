package com.minikano.f50_sms.modules.at

import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

private const val MAX_REDIRECTS = 10
private val redirectCodes = setOf(300, 301, 302, 303, 307, 308)

// Auth headers of UFI-TOOLS itself, not custom kano- headers meant for the target
private val ownAuthHeaderNames = setOf("kano-t", "kano-sign")

class ForbiddenTargetException : UnknownHostException("Access to target address is not allowed.")

internal class LocalNetwork(val address: InetAddress, val prefixLength: Int)

internal class ProxyHeaders(val headers: Headers, val privateNames: Set<String>)

private fun localNetworks(): List<LocalNetwork> = try {
    NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .flatMap { it.interfaceAddresses }
        .filter { it?.address != null }
        .map { LocalNetwork(it.address, it.networkPrefixLength.toInt()) }
} catch (e: Exception) {
    emptyList()
}

// Private, loopback, carrier-grade NAT (CGNAT) and ULA addresses and the device's own addresses are forbidden.
// 198.18.0.0/15 is allowed: proxy apps on the device use it for fake-ip, and every domain
// then resolves to that range.
internal fun isForbiddenAddress(
    address: InetAddress,
    locals: List<LocalNetwork> = localNetworks()
): Boolean {
    if (address.isAnyLocalAddress || // 0.0.0.0
        address.isLoopbackAddress || // 127.0.0.1, ::1
        address.isLinkLocalAddress || // 169.254.x.x
        address.isSiteLocalAddress || // 192.168.x.x, 10.x.x.x, 172.16.x.x
        address.isMulticastAddress
    ) return true

    val bytes = address.address
    if (address is Inet4Address) {
        val first = bytes[0].toInt() and 0xff
        val second = bytes[1].toInt() and 0xff
        if (first == 0 || first >= 240 ||
            (first == 100 && second in 64..127) || // 100.64.0.0/10
            (first == 192 && second == 0 && bytes[2].toInt() == 0) // 192.0.0.0/24
        ) return true
    } else {
        if ((bytes[0].toInt() and 0xfe) == 0xfc) return true // fc00::/7
        val embedded = embeddedIpv4(bytes)
        if (embedded != null && isForbiddenAddress(embedded, locals)) return true
    }

    return locals.any { local ->
        local.address == address ||
                // LAN devices in the same IPv6 prefix as this device
                (address is Inet6Address && local.address is Inet6Address &&
                        local.prefixLength in 64..128 &&
                        samePrefix(bytes, local.address.address, local.prefixLength))
    }
}

// The IPv4 address embedded in IPv4-mapped/compatible, NAT64 (64:ff9b::/96) and 6to4 (2002::/16) addresses
private fun embeddedIpv4(bytes: ByteArray): InetAddress? {
    fun prefixIs(vararg prefix: Int) =
        prefix.withIndex().all { (i, v) -> (bytes[i].toInt() and 0xff) == v }

    val start = when {
        prefixIs(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff) -> 12
        prefixIs(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0) -> 12
        prefixIs(0, 0x64, 0xff, 0x9b, 0, 0, 0, 0, 0, 0, 0, 0) -> 12
        prefixIs(0x20, 0x02) -> 2
        else -> return null
    }
    return InetAddress.getByAddress(bytes.copyOfRange(start, start + 4))
}

private fun samePrefix(a: ByteArray, b: ByteArray, prefixLength: Int): Boolean =
    (0 until prefixLength).all { bit ->
        val mask = 0x80 shr (bit % 8)
        (a[bit / 8].toInt() and mask) == (b[bit / 8].toInt() and mask)
    }

fun isForbiddenHost(url: HttpUrl): Boolean {
    val host = url.host.trimEnd('.')
    if (forbiddenDomains.any { it.equals(host, ignoreCase = true) }) return true
    return try {
        InetAddress.getAllByName(host).any { isForbiddenAddress(it) }
    } catch (e: Exception) {
        true
    }
}

// Also check the addresses actually used for the connection, to prevent DNS rebinding
internal object GuardedDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = Dns.SYSTEM.lookup(hostname)
        if (addresses.any { isForbiddenAddress(it) }) throw ForbiddenTargetException()
        return addresses
    }
}

// When a browser opens a page, Accept explicitly contains text/html; fetch sends */* by default.
// Sec-Fetch-* cannot be used here: browsers do not send those headers over plain HTTP.
internal fun isDocumentRequest(accept: String?): Boolean =
    accept?.contains("text/html", ignoreCase = true) == true

// privateNames: headers set explicitly with the kano- prefix; only the site first requested may receive them
internal fun buildProxyHeaders(entries: Iterable<Map.Entry<String, List<String>>>): ProxyHeaders {
    val builder = Headers.Builder()
    val privateNames = mutableSetOf<String>()
    for ((key, values) in entries) {
        if (key.lowercase() in ownAuthHeaderNames) continue
        if (key.startsWith("kano-", ignoreCase = true)) {
            val name = if (key.contains("kano-cookie", ignoreCase = true)) "Cookie" else key.substring(5)
            builder.addUnsafeNonAscii(name, values.first())
            privateNames.add(name)
        } else if (isSafeHeader(key)) {
            builder.addUnsafeNonAscii(key, values.first())
        }
    }
    return ProxyHeaders(builder.build(), privateNames)
}

// Builds the request for the next hop; returns null if there is no redirect
internal fun nextRedirect(
    request: Request,
    code: Int,
    location: String?,
    privateNames: Set<String>
): Request? {
    if (code !in redirectCodes || location == null) return null
    val target = request.url.resolve(location) ?: return null // only http/https
    val builder = request.newBuilder().url(target)

    if (code != 307 && code != 308 && request.method != "GET" && request.method != "HEAD") {
        builder.method("GET", null).removeHeader("Content-Type")
    }

    val sameOrigin = target.scheme == request.url.scheme &&
            target.host == request.url.host &&
            target.port == request.url.port
    if (!sameOrigin) privateNames.forEach { builder.removeHeader(it) }

    return builder.build()
}

// Follows redirects manually and checks the target of every hop; all hops share one total timeout
internal fun executeGuarded(
    client: OkHttpClient,
    firstRequest: Request,
    privateNames: Set<String>,
    isForbidden: (HttpUrl) -> Boolean = ::isForbiddenHost
): Response {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(client.callTimeoutMillis.toLong())
    var request = firstRequest
    repeat(MAX_REDIRECTS + 1) {
        if (isForbidden(request.url)) throw ForbiddenTargetException()
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) throw IOException("timeout")
        val call = client.newCall(request)
        call.timeout().timeout(remaining, TimeUnit.NANOSECONDS)
        val response = call.execute()
        val next = nextRedirect(request, response.code, response.header("Location"), privateNames)
            ?: return response
        response.close()
        request = next
    }
    throw IOException("Too many redirects")
}
