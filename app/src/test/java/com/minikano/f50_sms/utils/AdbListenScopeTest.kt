package com.minikano.f50_sms.utils

import com.minikano.f50_sms.utils.AdbListenScope.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbListenScopeTest {
    private fun next(
        usb: Boolean, lan: Boolean, local: Boolean, lanOpen: Boolean?,
        applied: Boolean? = null, localOnly: Boolean = true
    ) = AdbListenScope.nextAction(usb, lan, local, lanOpen, applied, localOnly)

    @Test
    fun wirelessOff_neverOpensPortToNetwork() {
        val scripts = listOf(
            AdbListenScope.buildPropScript(false),
            AdbListenScope.buildApplyScript(false, usbEnabled = true),
            AdbListenScope.buildApplyScript(false, usbEnabled = false)
        )
        scripts.forEach {
            assertFalse(it.contains("tcp.port 5555"))
            assertTrue(it.contains("setprop persist.service.adb.tcp.port 0"))
            assertTrue(it.contains("setprop service.adb.tcp.port 0"))
            assertTrue(it.contains("setprop service.adb.listen_addrs tcp:localhost:5555"))
        }
        assertTrue(scripts[1].contains("setprop ctl.restart adbd"))
        assertTrue(scripts[2].contains("setprop ctl.stop adbd"))
    }

    @Test
    fun wirelessOn_listensOnAllInterfaces() {
        val script = AdbListenScope.buildApplyScript(true, usbEnabled = false)
        assertTrue(script.contains("setprop service.adb.listen_addrs ''"))
        assertTrue(script.contains("setprop service.adb.tcp.port 5555"))
        assertTrue(script.contains("setprop ctl.restart adbd"))
    }

    @Test
    fun statusLine_isMatchedPerMode() {
        val tag = "KANO_ADBD_WAKE_STATUS="
        assertTrue(AdbListenScope.isApplied("x\n${tag}0:5555:\n", true))
        assertFalse(AdbListenScope.isApplied("${tag}0:5555:tcp:localhost:5555", true))
        assertFalse(AdbListenScope.isApplied("${tag}1:5555:", true))
        assertTrue(AdbListenScope.isApplied("${tag}0:0:tcp:localhost:5555", false))
        // The firmware rejected listen_addrs: the port is closed, so this counts as done
        assertTrue(AdbListenScope.isApplied("${tag}0:0:", false))
        assertFalse(AdbListenScope.isApplied("${tag}0:5555:", false))
        assertFalse(AdbListenScope.isApplied(null, false))
    }

    @Test
    fun wirelessOff_closesLeftoverNetworkPort() {
        // Left by an older version, or wireless ADB was just turned off: close it whether
        // or not wired debugging is on
        assertEquals(Action.APPLY, next(usb = true, lan = false, local = true, lanOpen = true))
        assertEquals(Action.APPLY, next(usb = false, lan = false, local = true, lanOpen = true))
        assertEquals(Action.APPLY, next(usb = true, lan = false, local = true, lanOpen = true, applied = true))
        // Once handled, do not keep restarting adbd
        assertEquals(Action.CONNECT, next(usb = true, lan = false, local = true, lanOpen = true, applied = false))
    }

    @Test
    fun wirelessOff_usesLoopbackOnlyOnce() {
        assertEquals(Action.APPLY, next(usb = true, lan = false, local = false, lanOpen = false))
        assertEquals(Action.WAIT_PORT, next(usb = true, lan = false, local = false, lanOpen = false, applied = false))
        assertEquals(Action.CONNECT, next(usb = true, lan = false, local = true, lanOpen = false, applied = false))
        // Android 10 and earlier cannot listen on loopback only, so adbd is not restarted
        assertEquals(Action.WAIT_PORT, next(usb = true, lan = false, local = false, lanOpen = false, localOnly = false))
        assertEquals(Action.WAIT_SETTING, next(usb = false, lan = false, local = false, lanOpen = false))
    }

    @Test
    fun wirelessOn_keepsWorking() {
        assertEquals(Action.APPLY, next(usb = false, lan = true, local = false, lanOpen = false))
        assertEquals(Action.APPLY, next(usb = false, lan = true, local = false, lanOpen = false, applied = true))
        assertEquals(Action.CONNECT, next(usb = false, lan = true, local = true, lanOpen = true))
        // Switch from loopback only to all interfaces
        assertEquals(Action.APPLY, next(usb = true, lan = true, local = true, lanOpen = false, applied = false))
        // Leave things as they are when exposure is unknown
        assertEquals(Action.CONNECT, next(usb = true, lan = true, local = true, lanOpen = null))
    }
}
