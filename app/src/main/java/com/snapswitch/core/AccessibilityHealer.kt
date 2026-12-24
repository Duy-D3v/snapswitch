package com.snapswitch.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure + runtime Accessibility self-heal helper backed by WRITE_SECURE_SETTINGS.
 *
 * Key Mapper-style durability without root:
 * - Once granted via Shizuku (`pm grant com.snapswitch android.permission.WRITE_SECURE_SETTINGS`),
 *   SnapSwitch keeps this permission permanently across reboots and APK updates.
 * - Strictly preserves Key Mapper and every other enabled Accessibility service when rewriting
 *   `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`.
 */
object AccessibilityHealer {

    private const val TAG = "SnapSwitchA11yHeal"
    const val SERVICE_CLASS_NAME = "com.snapswitch.service.SnapSwitchAccessibilityService"
    private const val MIN_HEAL_INTERVAL_MS = 8_000L
    private const val TOGGLE_RESTART_DELAY_MS = 150L

    private val lastHealElapsedMs = AtomicLong(0L)

    fun canonicalComponentName(packageName: String): String = "$packageName/$SERVICE_CLASS_NAME"

    fun parseEnabledServices(raw: String?): List<String> {
        if (raw.isNullOrBlank() || raw.trim().equals("null", ignoreCase = true)) {
            return emptyList()
        }
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (part in raw.split(':')) {
            val token = part.trim()
            if (token.isEmpty()) continue
            if (seen.add(token)) {
                out.add(token)
            }
        }
        return out
    }

    fun isSelfComponent(
        entry: String,
        packageName: String,
        serviceClassName: String = SERVICE_CLASS_NAME
    ): Boolean {
        val token = entry.trim()
        if (token.isEmpty() || packageName.isEmpty()) return false
        val full = "$packageName/$serviceClassName"
        if (token == full) return true
        if (serviceClassName.startsWith("$packageName.")) {
            val short = "$packageName/.${serviceClassName.removePrefix("$packageName.")}"
            if (token == short) return true
        }
        return false
    }

    fun isServiceListed(
        raw: String?,
        packageName: String,
        serviceClassName: String = SERVICE_CLASS_NAME
    ): Boolean = parseEnabledServices(raw).any { isSelfComponent(it, packageName, serviceClassName) }

    fun buildEnabledServicesList(
        raw: String?,
        packageName: String,
        serviceClassName: String = SERVICE_CLASS_NAME,
        includeSelf: Boolean
    ): String {
        val others = parseEnabledServices(raw).filterNot {
            isSelfComponent(it, packageName, serviceClassName)
        }
        val result = ArrayList<String>(others.size + if (includeSelf) 1 else 0)
        result.addAll(others)
        if (includeSelf) {
            result.add("$packageName/$serviceClassName")
        }
        return result.joinToString(":")
    }

    fun hasWriteSecureSettings(context: Context): Boolean = try {
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun isListedInSecureSettings(context: Context): Boolean = try {
        val raw = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )
        isServiceListed(raw, context.packageName)
    } catch (_: Throwable) {
        false
    }

    /**
     * Enables or force-restarts SnapSwitchAccessibilityService via Settings.Secure.
     * Call from a background thread when [forceRestart] is true (sleeps 150ms to flush dead binding).
     */
    fun enableOrRestartViaSecureSettings(
        context: Context,
        forceRestart: Boolean,
        bypassCooldown: Boolean = false
    ): Boolean {
        if (!hasWriteSecureSettings(context)) return false
        val now = SystemClock.elapsedRealtime()
        if (!bypassCooldown) {
            val last = lastHealElapsedMs.get()
            if (last > 0L && now - last < MIN_HEAL_INTERVAL_MS) {
                return false
            }
            if (!lastHealElapsedMs.compareAndSet(last, now)) {
                return false
            }
        } else {
            lastHealElapsedMs.set(now)
        }

        return try {
            val cr = context.contentResolver
            val pkg = context.packageName
            val current = Settings.Secure.getString(
                cr,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
            val listed = isServiceListed(current, pkg)
            val enabledFlag = Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0)

            if (listed && forceRestart) {
                val withoutSelf = buildEnabledServicesList(current, pkg, includeSelf = false)
                Settings.Secure.putString(
                    cr,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    withoutSelf
                )
                try {
                    Thread.sleep(TOGGLE_RESTART_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                val withSelf = buildEnabledServicesList(current, pkg, includeSelf = true)
                Settings.Secure.putString(
                    cr,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    withSelf
                )
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                Log.i(TAG, "Restarted AccessibilityService via WRITE_SECURE_SETTINGS")
            } else if (!listed || enabledFlag != 1) {
                val withSelf = buildEnabledServicesList(current, pkg, includeSelf = true)
                Settings.Secure.putString(
                    cr,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    withSelf
                )
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                Log.i(TAG, "Enabled AccessibilityService via WRITE_SECURE_SETTINGS")
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "enableOrRestartViaSecureSettings failed: ${t.message}")
            false
        }
    }
}
