package com.snapswitch

import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Log
import com.snapswitch.shizuku.ShizukuBridge
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.ShizukuProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SnapSwitchApp : Application() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // Runs before ContentProvider.onCreate() so ShizukuProvider skips Sui IPC probing
        // (safe for non-rooted Shizuku; keeps ShizukuProvider.call("sendBinder") working).
        try {
            ShizukuProvider.disableAutomaticSuiInitialization()
        } catch (_: Throwable) {
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                HiddenApiBypass.addHiddenApiExemptions("")
            }
        } catch (_: Throwable) {
        }
    }

    override fun onCreate() {
        super.onCreate()
        installCrashLogger()
        // Keep Shizuku binder/permission listeners alive process-wide even when
        // AccessibilityService is disabled or killed by HyperOS.
        ShizukuBridge.ensureInitialized()
    }

    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                val trace = Log.getStackTraceString(throwable)
                val entry = "SnapSwitch v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) " +
                    "SDK=${Build.VERSION.SDK_INT} $timestamp [${thread.name}]\n$trace"
                File(filesDir, CRASH_LOG_FILE).writeText(entry)
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        const val CRASH_LOG_FILE = "last_crash.log"

        fun readLastCrash(context: Context): String? {
            return try {
                val file = File(context.filesDir, CRASH_LOG_FILE)
                if (file.isFile) {
                    file.readText().takeIf { it.isNotBlank() }
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
        }

        fun clearLastCrash(context: Context) {
            try {
                val file = File(context.filesDir, CRASH_LOG_FILE)
                if (file.exists()) {
                    file.delete()
                }
            } catch (_: Throwable) {
            }
        }
    }
}
