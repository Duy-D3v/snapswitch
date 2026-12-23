package com.snapswitch.core

import android.view.InputDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareKeyboardDetectorTest {

    @Test
    fun acceptsPhysicalBluetoothUsbAndPogoPinKeyboards() {
        assertTrue(
            HardwareKeyboardDetector.isPhysicalAlphabeticKeyboard(
                isVirtual = false,
                isEnabled = true,
                sources = InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD,
                keyboardType = InputDevice.KEYBOARD_TYPE_ALPHABETIC,
                hasTabKey = true,
                hasAlphaKey = true,
                hasAltKey = true
            )
        )
    }

    @Test
    fun rejectsVirtualGpioTouchscreenDisabledAndIncompleteDevices() {
        // Virtual device
        assertFalse(
            HardwareKeyboardDetector.isPhysicalAlphabeticKeyboard(
                isVirtual = true,
                isEnabled = true,
                sources = InputDevice.SOURCE_KEYBOARD,
                keyboardType = InputDevice.KEYBOARD_TYPE_ALPHABETIC,
                hasTabKey = true,
                hasAlphaKey = true,
                hasAltKey = true
            )
        )
        // Disabled / detached Pogo-Pin cover
        assertFalse(
            HardwareKeyboardDetector.isPhysicalAlphabeticKeyboard(
                isVirtual = false,
                isEnabled = false,
                sources = InputDevice.SOURCE_KEYBOARD,
                keyboardType = InputDevice.KEYBOARD_TYPE_ALPHABETIC,
                hasTabKey = true,
                hasAlphaKey = true,
                hasAltKey = true
            )
        )
        // GPIO volume / power keys (NON_ALPHABETIC)
        assertFalse(
            HardwareKeyboardDetector.isPhysicalAlphabeticKeyboard(
                isVirtual = false,
                isEnabled = true,
                sources = InputDevice.SOURCE_KEYBOARD,
                keyboardType = InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC,
                hasTabKey = false,
                hasAlphaKey = false,
                hasAltKey = false
            )
        )
        // Touchscreen / stylus (no SOURCE_KEYBOARD)
        assertFalse(
            HardwareKeyboardDetector.isPhysicalAlphabeticKeyboard(
                isVirtual = false,
                isEnabled = true,
                sources = InputDevice.SOURCE_TOUCHSCREEN,
                keyboardType = InputDevice.KEYBOARD_TYPE_ALPHABETIC,
                hasTabKey = true,
                hasAlphaKey = true,
                hasAltKey = true
            )
        )
        // Incomplete keypad missing Alt or Tab
        assertFalse(
            HardwareKeyboardDetector.isPhysicalAlphabeticKeyboard(
                isVirtual = false,
                isEnabled = true,
                sources = InputDevice.SOURCE_KEYBOARD,
                keyboardType = InputDevice.KEYBOARD_TYPE_ALPHABETIC,
                hasTabKey = true,
                hasAlphaKey = true,
                hasAltKey = false
            )
        )
    }

    @Test
    fun resolveRuntimeStatusReportsStoppedStandbyAndActiveStatesAccurately() {
        // Service stopped without keyboard
        val stoppedNoKb = HardwareKeyboardDetector.resolveRuntimeStatus(
            serviceRunning = false,
            hasKeyFilter = false,
            keyboardOnlyMode = true,
            isActiveForKeyboard = false,
            keyboardName = null
        )
        assertFalse(stoppedNoKb.keyboardConnected)
        assertEquals("NOT DETECTED", stoppedNoKb.keyboardBadge)
        assertEquals(HardwareKeyboardDetector.EngineState.STOPPED, stoppedNoKb.engineState)
        assertEquals("STOPPED", stoppedNoKb.engineBadge)

        // Service stopped with keyboard connected (blank spaces treated as absent elsewhere)
        val stoppedWithKb = HardwareKeyboardDetector.resolveRuntimeStatus(
            serviceRunning = false,
            hasKeyFilter = true,
            keyboardOnlyMode = true,
            isActiveForKeyboard = false,
            keyboardName = "Xiaomi Pad Keyboard"
        )
        assertTrue(stoppedWithKb.keyboardConnected)
        assertEquals("CONNECTED", stoppedWithKb.keyboardBadge)
        assertTrue(stoppedWithKb.keyboardDetail.contains("Xiaomi Pad Keyboard"))
        assertEquals(HardwareKeyboardDetector.EngineState.STOPPED, stoppedWithKb.engineState)

        // Service running without key filter capability
        val noKeyFilter = HardwareKeyboardDetector.resolveRuntimeStatus(
            serviceRunning = true,
            hasKeyFilter = false,
            keyboardOnlyMode = true,
            isActiveForKeyboard = true,
            keyboardName = "USB Keyboard"
        )
        assertEquals(HardwareKeyboardDetector.EngineState.STOPPED, noKeyFilter.engineState)
        assertEquals("NO KEY ACCESS", noKeyFilter.engineBadge)

        // Keyboard-only ON + no keyboard -> STANDBY
        val standby = HardwareKeyboardDetector.resolveRuntimeStatus(
            serviceRunning = true,
            hasKeyFilter = true,
            keyboardOnlyMode = true,
            isActiveForKeyboard = false,
            keyboardName = "   "
        )
        assertFalse(standby.keyboardConnected)
        assertEquals("NOT DETECTED", standby.keyboardBadge)
        assertEquals(HardwareKeyboardDetector.EngineState.STANDBY, standby.engineState)
        assertEquals("STANDBY", standby.engineBadge)

        // Keyboard-only ON + keyboard connected -> ACTIVE
        val activeKb = HardwareKeyboardDetector.resolveRuntimeStatus(
            serviceRunning = true,
            hasKeyFilter = true,
            keyboardOnlyMode = true,
            isActiveForKeyboard = true,
            keyboardName = "Xiaomi Pad Keyboard"
        )
        assertTrue(activeKb.keyboardConnected)
        assertEquals("CONNECTED", activeKb.keyboardBadge)
        assertEquals(HardwareKeyboardDetector.EngineState.ACTIVE, activeKb.engineState)
        assertEquals("ACTIVE", activeKb.engineBadge)
        assertTrue(activeKb.engineDetail.contains("Xiaomi Pad Keyboard"))

        // Keyboard-only OFF (always-on) + no keyboard -> ACTIVE
        val alwaysOnNoKb = HardwareKeyboardDetector.resolveRuntimeStatus(
            serviceRunning = true,
            hasKeyFilter = true,
            keyboardOnlyMode = false,
            isActiveForKeyboard = true,
            keyboardName = null
        )
        assertFalse(alwaysOnNoKb.keyboardConnected)
        assertEquals(HardwareKeyboardDetector.EngineState.ACTIVE, alwaysOnNoKb.engineState)
        assertTrue(alwaysOnNoKb.engineDetail.contains("Always-on (Keyboard-Only OFF)"))
    }
}
