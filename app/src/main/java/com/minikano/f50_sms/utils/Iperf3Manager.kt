package com.minikano.f50_sms.utils

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Owns only the app's iperf3 servers. Never binds a wildcard or cellular/VPN address. */
object Iperf3Manager {
    private const val TAG = "UFI_TOOLS_LOG_Iperf3"
    private const val PREFS = "kano_ZTE_store"
    private const val AUTO_START = "iperf3_auto_start"
    private const val PORT = 5201
    private val interfacePrefixes = listOf("br", "ap", "wlan", "swlan", "rndis", "usb", "eth", "en", "bnep")
    private val servers = mutableMapOf<String, Process>()
    private var initialized = false
    private var requested = false
    private var monitor: ScheduledExecutorService? = null
    private var lastError: String? = null

    @Synchronized
    fun initialize(context: Context) {
        if (initialized) return
        initialized = true
        stopLegacyServers(context)
        if (context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(AUTO_START, false)) {
            requested = true
            reconcile(context)
            monitor(context.applicationContext)
        }
    }

    @Synchronized
    fun status(context: Context): JSONObject {
        initialize(context)
        removeExited()
        return JSONObject()
            .put("enabled", requested)
            .put("auto_start", context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(AUTO_START, false))
            .put("hosts", JSONArray(servers.keys.sorted()))
            .put("port", PORT)
            .put("error", lastError ?: JSONObject.NULL)
    }

    @Synchronized
    fun update(context: Context, enabled: Boolean?, autoStart: Boolean?): JSONObject {
        initialize(context)
        if (enabled != null) {
            requested = enabled
            if (enabled) {
                reconcile(context)
                if (servers.isEmpty()) {
                    requested = false
                    stopMonitor()
                    throw IllegalStateException(lastError ?: "iperf3 启动失败")
                }
                monitor(context.applicationContext)
            } else {
                stopServers()
                stopMonitor()
                lastError = null
            }
        }
        if (autoStart != null) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) {
                putBoolean(AUTO_START, autoStart)
            }
        }
        return status(context).put("result", "success")
    }

    @Synchronized
    fun shutdown() {
        requested = false
        stopMonitor()
        stopServers()
        lastError = null
        initialized = false
    }

    // Network interfaces may appear after boot, or change while the hotspot/USB is reconfigured.
    // Run only while a server is requested; keep existing healthy listeners in place.
    private fun monitor(context: Context) {
        if (monitor != null) return
        monitor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "ufi-iperf3-monitor").apply { isDaemon = true }
        }.also { executor ->
            executor.scheduleWithFixedDelay({
                synchronized(this) {
                    if (requested) reconcile(context)
                }
            }, 30, 30, TimeUnit.SECONDS)
        }
    }

    private fun stopMonitor() {
        monitor?.shutdownNow()
        monitor = null
    }

    private fun lanAddresses(): Set<String> = NetworkInterface.getNetworkInterfaces()?.asSequence()
        ?.filter { it.isUp && !it.isLoopback && interfacePrefixes.any { prefix -> it.name.startsWith(prefix) } }
        ?.flatMap { it.inetAddresses.asSequence() }
        ?.filter { it is Inet4Address && (it.isSiteLocalAddress || it.isLinkLocalAddress) }
        ?.mapNotNull { it.hostAddress }
        ?.toSortedSet().orEmpty()

    private fun removeExited() {
        servers.entries.removeAll { (_, process) -> !process.isAlive }
    }

    private fun reconcile(context: Context) {
        try {
            val addresses = lanAddresses()
            removeExited()
            for (host in servers.keys.toList()) {
                if (host !in addresses) servers.remove(host)?.let { stopProcess(it) }
            }
            if (addresses.isEmpty()) {
                lastError = "未找到可用的局域网 IPv4 地址 / No LAN IPv4 address available"
                return
            }
            val executable = File(context.filesDir, "iperf3")
            if (!executable.exists()) {
                context.assets.open("shell/iperf3").use { input ->
                    executable.outputStream().use { output -> input.copyTo(output) }
                }
            }
            check(executable.setExecutable(true) || executable.canExecute()) { "iperf3 无法执行" }
            for (host in addresses) {
                if (servers[host]?.isAlive == true) continue
                val process = ProcessBuilder(executable.absolutePath, "-s", "-4", "-B", host, "-p", PORT.toString())
                    .redirectErrorStream(true)
                    .start()
                val reader = Thread({
                    runCatching {
                        process.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { line -> KanoLog.d(TAG, line) }
                        }
                    }
                }, "ufi-iperf3-output").apply { isDaemon = true; start() }
                try {
                    // Probe only a newly launched server. Existing tests are never interrupted.
                    var ready = false
                    repeat(20) {
                        if (!ready && process.isAlive) {
                            Thread.sleep(50)
                            ready = runCatching {
                                Socket().use { it.connect(InetSocketAddress(host, PORT), 100) }
                                true
                            }.getOrDefault(false)
                        }
                    }
                    if (ready && process.isAlive) {
                        servers[host] = process
                        KanoLog.d(TAG, "iperf3 已监听 $host:$PORT")
                    } else {
                        stopProcess(process)
                        reader.join(200)
                        lastError = "iperf3 无法监听 $host:$PORT，请检查端口占用 / Cannot listen on $host:$PORT"
                    }
                } catch (e: Exception) {
                    stopProcess(process)
                    throw e
                }
            }
            if (servers.isNotEmpty()) lastError = null
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            lastError = e.message ?: "iperf3 启动失败"
            KanoLog.e(TAG, "iperf3 启动失败", e)
        }
    }

    private fun stopServers() {
        servers.values.forEach { stopProcess(it) }
        servers.clear()
    }

    private fun stopProcess(process: Process) {
        process.destroy()
        if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            process.waitFor(500, TimeUnit.MILLISECONDS)
        }
        runCatching { process.inputStream.close() }
    }

    // Retire the permanent server started by older app versions, without killing other apps'
    // iperf3 processes or clients. Android permits inspecting and signalling our own UID.
    private fun stopLegacyServers(context: Context) {
        val executable = File(context.filesDir, "iperf3").absolutePath
        File("/proc").listFiles()?.forEach { dir ->
            val pid = dir.name.toIntOrNull() ?: return@forEach
            runCatching {
                val args = File(dir, "cmdline").readText().split('\u0000')
                if (args.firstOrNull() == executable && "-s" in args) android.os.Process.killProcess(pid)
            }
        }
    }
}
