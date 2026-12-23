package com.snapswitch.core

import android.view.InputDevice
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
}
