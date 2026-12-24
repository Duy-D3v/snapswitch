package com.snapswitch.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.snapswitch.R
import com.snapswitch.core.AccessibilityHealer
import com.snapswitch.core.SnapSwitchPrefs
import com.snapswitch.ui.MainActivity

/**
 * Optional ultra-lightweight foreground service ("HyperOS Clear-All Shield").
 *
 * Design discipline:
 * - Zero timers, zero wakelocks, zero polling loops, zero background threads.
 * - Uses a silent NotificationManager.IMPORTANCE_MIN channel (no sound, no vibration, no badge).
 * - Exists solely to keep the SnapSwitch daemon process at foreground OOM_ADJ priority
 *   against HyperOS's aggressive "Clear All" memory cleaner.
 */
class KeepAliveService : Service() {

    override fun onCreate() {
        super.onCreate()
        ensureSilentChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            ensureSilentChannel()
            val notification = buildSilentNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isRunning = true
            Log.i(SnapSwitchAccessibilityService.VERIFY_TAG, "KeepAliveService active (IMPORTANCE_MIN)")
            if (SnapSwitchAccessibilityService.instance == null &&
                SnapSwitchPrefs(this).autoHealAccessibility &&
                AccessibilityHealer.hasWriteSecureSettings(this)
            ) {
                val appCtx = applicationContext
                Thread({
                    AccessibilityHealer.enableOrRestartViaSecureSettings(
                        context = appCtx,
                        forceRestart = true
                    )
                }, "SnapSwitch-KeepAliveHeal").apply { isDaemon = true }.start()
            }
        } catch (t: Throwable) {
            isRunning = false
            Log.w(SnapSwitchAccessibilityService.VERIFY_TAG, "KeepAliveService startForeground skipped: ${t.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Safe no-op: never tear down daemon keep-alive when MainActivity task is dismissed.
    }

    override fun onDestroy() {
        isRunning = false
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureSilentChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Background Keep-Alive",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Silent minimal notification keeping Alt+Tab active on HyperOS"
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildSilentNotification(): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_snapswitch)
            .setContentTitle("SnapSwitch shield active")
            .setContentText("Accessibility protection ready • Safe to hide in notification settings")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setContentIntent(contentIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "snapswitch_keep_alive"
        const val NOTIFICATION_ID = 10042
        private const val ACTION_STOP = "com.snapswitch.ACTION_STOP_KEEP_ALIVE"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            try {
                val appCtx = context.applicationContext
                val intent = Intent(appCtx, KeepAliveService::class.java)
                // Always use startService() (never startForegroundService()) so Android 15–17
                // never arm a fatal ForegroundServiceDidNotStartInTimeException timer if the OS
                // blocks background FGS promotion. onStartCommand() promotes immediately via startForeground().
                appCtx.startService(intent)
            } catch (t: Throwable) {
                Log.w(SnapSwitchAccessibilityService.VERIFY_TAG, "KeepAliveService.start skipped: ${t.message}")
            }
        }

        fun stop(context: Context) {
            try {
                val appCtx = context.applicationContext
                appCtx.stopService(Intent(appCtx, KeepAliveService::class.java))
            } catch (_: Throwable) {
            }
            isRunning = false
        }
    }
}
