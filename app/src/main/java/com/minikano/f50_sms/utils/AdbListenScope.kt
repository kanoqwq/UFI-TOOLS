package com.minikano.f50_sms.utils

/**
 * Listening scope of adbd: all interfaces only when the user turns on wireless ADB,
 * otherwise loopback only, for the app itself.
 *
 * service.adb.listen_addrs is supported since Android 11 and overrides service.adb.tcp.port.
 * Older versions ignore it, and the TCP port then stays closed.
 */
object AdbListenScope {
    private const val LOCAL_ADDR = "tcp:localhost:5555"
    private const val STATUS_TAG = "KANO_ADBD_WAKE_STATUS="

    enum class Action { WAIT_SETTING, APPLY, WAIT_PORT, CONNECT }

    /** Only sets the properties; adbd reads them on its next start. 0 masks persist.adb.tcp.port, as `adb usb` does. */
    fun buildPropScript(lanEnabled: Boolean): String {
        return if (lanEnabled) {
            """
                setprop service.adb.listen_addrs ''
                setprop persist.service.adb.tcp.port 5555
                setprop service.adb.tcp.port 5555
            """.trimIndent()
        } else {
            """
                setprop persist.service.adb.tcp.port 0
                setprop service.adb.tcp.port 0
                setprop service.adb.listen_addrs $LOCAL_ADDR
            """.trimIndent()
        }
    }

    /** Sets the properties and restarts adbd now, or stops it when both debugging switches are off. */
    fun buildApplyScript(lanEnabled: Boolean, usbEnabled: Boolean): String {
        val control = if (lanEnabled || usbEnabled) "restart" else "stop"
        return buildPropScript(lanEnabled) + "\n" + """
            setprop ctl.$control adbd
            printf '$STATUS_TAG%s:%s:%s\n' "${'$'}?" "${'$'}(getprop service.adb.tcp.port)" "${'$'}(getprop service.adb.listen_addrs)"
        """.trimIndent()
    }

    /** When off, only the TCP port has to be closed. If the firmware rejects listen_addrs, loopback is unavailable, but adbd must not be restarted over and over. */
    fun isApplied(output: String?, lanEnabled: Boolean): Boolean {
        return output?.lineSequence()?.map { it.trim() }?.any {
            if (lanEnabled) it == STATUS_TAG + "0:5555:" else it.startsWith(STATUS_TAG + "0:0:")
        } == true
    }

    /**
     * @param lanOpen whether 5555 is open beyond this device; null if unknown
     * @param appliedLan the last scope applied successfully in this run; null if none yet
     */
    fun nextAction(
        usbEnabled: Boolean,
        lanEnabled: Boolean,
        localOpen: Boolean,
        lanOpen: Boolean?,
        appliedLan: Boolean?,
        canListenLocalOnly: Boolean
    ): Action {
        // The scope does not match the wireless ADB switch: an exposed port left by an
        // older version, or the user has just changed the switch
        val scopeMismatch = localOpen && lanOpen != null && lanOpen != lanEnabled
        return when {
            scopeMismatch && appliedLan != lanEnabled -> Action.APPLY
            !usbEnabled && !lanEnabled -> Action.WAIT_SETTING
            localOpen -> Action.CONNECT
            // Applying loopback-only once is enough, because the properties last until reboot.
            // This avoids restarting adbd repeatedly and breaking wired debugging.
            lanEnabled || (canListenLocalOnly && appliedLan != false) -> Action.APPLY
            else -> Action.WAIT_PORT
        }
    }
}
