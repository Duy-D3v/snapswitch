package com.snapswitch.core

import android.content.Context
import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.KeyEvent

/**
 * Event-driven physical keyboard detector supporting Bluetooth, USB, and Pogo-Pin covers.
 * Rejects virtual devices, GPIO volume/power keys (NON_ALPHABETIC), touchscreens, styluses,
 * and disabled/detached keyboard docks.
 */
object HardwareKeyboardDetector {

    fun isPhysicalAlphabeticKeyboard(
        isVirtual: Boolean,
        isEnabled: Boolean,
        sources: Int,
        keyboardType: Int,
        hasTabKey: Boolean,
        hasAlphaKey: Boolean,
        hasAltKey: Boolean
    ): Boolean {
        if (isVirtual || !isEnabled) return false
        if ((sources and InputDevice.SOURCE_KEYBOARD) != InputDevice.SOURCE_KEYBOARD) return false
        if (keyboardType != InputDevice.KEYBOARD_TYPE_ALPHABETIC) return false
        return hasTabKey && hasAlphaKey && hasAltKey
    }

    fun findConnectedKeyboardName(context: Context? = null): String? {
        return try {
            val im = context?.getSystemService(Context.INPUT_SERVICE) as? InputManager
            val deviceIds = im?.inputDeviceIds ?: InputDevice.getDeviceIds()
            for (id in deviceIds) {
                val dev = im?.getInputDevice(id) ?: InputDevice.getDevice(id) ?: continue
                if (dev.isVirtual) continue
                if (!dev.isEnabled) continue
                if ((dev.sources and InputDevice.SOURCE_KEYBOARD) != InputDevice.SOURCE_KEYBOARD) continue
                if (dev.keyboardType != InputDevice.KEYBOARD_TYPE_ALPHABETIC) continue

                val keys = dev.hasKeys(
                    KeyEvent.KEYCODE_TAB,
                    KeyEvent.KEYCODE_A,
                    KeyEvent.KEYCODE_ALT_LEFT,
                    KeyEvent.KEYCODE_ALT_RIGHT
                )
                val matched = isPhysicalAlphabeticKeyboard(
                    isVirtual = dev.isVirtual,
                    isEnabled = dev.isEnabled,
                    sources = dev.sources,
                    keyboardType = dev.keyboardType,
                    hasTabKey = keys.getOrElse(0) { false },
                    hasAlphaKey = keys.getOrElse(1) { false },
                    hasAltKey = keys.getOrElse(2) { false } || keys.getOrElse(3) { false }
                )
                if (matched) {
                    return dev.name?.trim()?.takeIf { it.isNotBlank() } ?: "Hardware Keyboard"
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    fun hasConnectedKeyboard(context: Context? = null): Boolean =
        findConnectedKeyboardName(context) != null

    enum class EngineState { ACTIVE, STANDBY, STOPPED }

    data class RuntimeStatus(
        val keyboardConnected: Boolean,
        val keyboardBadge: String,
        val keyboardDetail: String,
        val engineState: EngineState,
        val engineBadge: String,
        val engineDetail: String
    )

    fun resolveRuntimeStatus(
        serviceRunning: Boolean,
        hasKeyFilter: Boolean,
        keyboardOnlyMode: Boolean,
        isActiveForKeyboard: Boolean,
        keyboardName: String?
    ): RuntimeStatus {
        val cleanKbName = keyboardName?.trim()?.takeIf { it.isNotBlank() }
        val kbConnected = cleanKbName != null
        val kbBadge = if (kbConnected) "CONNECTED" else "NOT DETECTED"
        val kbDetail = if (kbConnected) {
            "Detected: $cleanKbName"
        } else {
            "No Bluetooth, USB, or Pogo keyboard connected"
        }

        val (engineState, engineBadge, engineDetail) = when {
            !serviceRunning -> Triple(
                EngineState.STOPPED,
                "STOPPED",
                "Enable Accessibility Service to activate SnapSwitch"
            )
            !hasKeyFilter -> Triple(
                EngineState.STOPPED,
                "NO KEY ACCESS",
                "Re-enable Accessibility Service to allow key filtering"
            )
            keyboardOnlyMode && !isActiveForKeyboard -> Triple(
                EngineState.STANDBY,
                "STANDBY",
                "Sleeping (0% CPU, Shizuku off) • Waiting for keyboard"
            )
            keyboardOnlyMode && isActiveForKeyboard -> Triple(
                EngineState.ACTIVE,
                "ACTIVE",
                "Running • Listening for Alt+Tab (${cleanKbName ?: "Hardware Keyboard"})"
            )
            else -> Triple(
                EngineState.ACTIVE,
                "ACTIVE",
                if (cleanKbName != null) {
                    "Running • Always-on ($cleanKbName)"
                } else {
                    "Running • Always-on (Keyboard-Only OFF)"
                }
            )
        }

        return RuntimeStatus(
            keyboardConnected = kbConnected,
            keyboardBadge = kbBadge,
            keyboardDetail = kbDetail,
            engineState = engineState,
            engineBadge = engineBadge,
            engineDetail = engineDetail
        )
    }
}
