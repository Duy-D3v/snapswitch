package com.snapswitch.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.snapswitch.core.AccessibilityHealer
import com.snapswitch.core.SnapSwitchPrefs
import com.snapswitch.shizuku.ShizukuBridge

/**
 * Restores SnapSwitch Accessibility binding and KeepAlive shield after device reboot
 * or in-place APK updates, mirroring Key Mapper's WRITE_SECURE_SETTINGS durability pattern.
 */
class BootAndHealReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context?.applicationContext ?: return
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val pendingResult = goAsync()
        Thread({
            try {
                val prefs = SnapSwitchPrefs(ctx)
                if (prefs.autoHealAccessibility && SnapSwitchAccessibilityService.instance == null) {
                    if (AccessibilityHealer.hasWriteSecureSettings(ctx)) {
                        AccessibilityHealer.enableOrRestartViaSecureSettings(
                            context = ctx,
                            forceRestart = true
                        )
                    } else if (ShizukuBridge.hasPermission()) {
                        ShizukuBridge.ensureAccessibilityAndPersistenceAsync(
                            packageName = ctx.packageName,
                            serviceComponent = AccessibilityHealer.canonicalComponentName(ctx.packageName),
                            enableOrRestart = true
                        )
                    }
                }
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM &&
                    prefs.keepAliveEnabled &&
                    !KeepAliveService.isRunning
                ) {
                    KeepAliveService.start(ctx)
                }
            } catch (t: Throwable) {
                Log.w(SnapSwitchAccessibilityService.VERIFY_TAG, "BootAndHealReceiver error: ${t.message}")
            } finally {
                try {
                    pendingResult.finish()
                } catch (_: Throwable) {
                }
            }
        }, "SnapSwitch-BootHeal").apply { isDaemon = true }.start()
    }
}
