package com.snapswitch.shizuku

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import com.snapswitch.BuildConfig
import com.snapswitch.ISwitcherService
import com.snapswitch.RecentTaskInfo
import rikka.shizuku.Shizuku

/**
 * Manages the Shizuku Binder lifecycle and UserService connection.
 * Safe to call even when Shizuku is not installed, not running, or permission is denied.
 */
object ShizukuBridge {

    enum class Status {
        NOT_RUNNING,
        PERMISSION_REQUIRED,
        BINDING,
        CONNECTED
    }

    private const val TAG = "SnapSwitchShizuku"
    const val REQUEST_CODE_SHIZUKU = 10042

    @Volatile
    private var service: ISwitcherService? = null

    @Volatile
    private var isBinding: Boolean = false

    @Volatile
    private var listenersRegistered: Boolean = false

    private val statusListeners = LinkedHashSet<(Status) -> Unit>()

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, SwitcherUserService::class.java.name)
        )
            .tag("snapswitch_switcher")
            .daemon(false)
            .processNameSuffix("switcher")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            isBinding = false
            if (binder != null && binder.pingBinder()) {
                service = ISwitcherService.Stub.asInterface(binder)
                Log.i(TAG, "SwitcherUserService bound")
            } else {
                service = null
            }
            notifyStatusChanged()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBinding = false
            service = null
            Log.i(TAG, "SwitcherUserService disconnected")
            notifyStatusChanged()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received")
        ensureBoundIfPermitted()
        notifyStatusChanged()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "Shizuku binder dead")
        service = null
        isBinding = false
        notifyStatusChanged()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE_SHIZUKU && grantResult == PackageManager.PERMISSION_GRANTED) {
            ensureBoundIfPermitted()
        }
        notifyStatusChanged()
    }

    fun initialize() {
        if (!listenersRegistered) {
            synchronized(this) {
                if (!listenersRegistered) {
                    try {
                        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                        Shizuku.addBinderDeadListener(binderDeadListener)
                        Shizuku.addRequestPermissionResultListener(permissionResultListener)
                        listenersRegistered = true
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed registering Shizuku listeners: ${t.message}")
                    }
                }
            }
        }
        ensureBoundIfPermitted()
    }

    fun addStatusListener(listener: (Status) -> Unit) {
        synchronized(statusListeners) {
            statusListeners.add(listener)
        }
        listener(getStatus())
    }

    fun removeStatusListener(listener: (Status) -> Unit) {
        synchronized(statusListeners) {
            statusListeners.remove(listener)
        }
    }

    fun isShizukuRunning(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun hasPermission(): Boolean = try {
        isShizukuRunning() &&
            !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun getStatus(): Status {
        if (!isShizukuRunning()) return Status.NOT_RUNNING
        if (!hasPermission()) return Status.PERMISSION_REQUIRED
        val svc = service
        if (svc != null && svc.asBinder().pingBinder()) return Status.CONNECTED
        return Status.BINDING
    }

    fun requestPermission(): Boolean {
        return try {
            if (!isShizukuRunning() || Shizuku.isPreV11()) return false
            if (hasPermission()) {
                ensureBoundIfPermitted()
                return true
            }
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "requestPermission failed: ${t.message}")
            false
        }
    }

    fun ensureBoundIfPermitted() {
        if (!hasPermission()) return
        val existing = service
        if (existing != null && existing.asBinder().pingBinder()) return
        if (isBinding) return

        isBinding = true
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        } catch (t: Throwable) {
            isBinding = false
            Log.w(TAG, "bindUserService failed: ${t.message}")
        }
        notifyStatusChanged()
    }

    fun unbind() {
        try {
            if (isShizukuRunning()) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            }
        } catch (_: Throwable) {
        }
        service = null
        isBinding = false
        notifyStatusChanged()
    }

    fun getRecentTasks(maxCount: Int): List<RecentTaskInfo>? {
        val svc = getAliveService() ?: return null
        return try {
            svc.getRecentTasks(maxCount)
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku getRecentTasks failed: ${t.message}")
            service = null
            ensureBoundIfPermitted()
            null
        }
    }

    fun prepareZeroAnim(maxHoldMs: Int = 8000) {
        val svc = getAliveService() ?: return
        try {
            svc.prepareZeroAnim(maxHoldMs)
        } catch (_: Throwable) {
        }
    }

    fun cancelZeroAnim() {
        val svc = getAliveService() ?: return
        try {
            svc.cancelZeroAnim()
        } catch (_: Throwable) {
        }
    }

    fun switchToApp(
        taskId: Int,
        componentName: String,
        packageName: String,
        zeroAnim: Boolean,
        restoreDelayMs: Int
    ): Boolean {
        val svc = getAliveService() ?: return false
        return try {
            svc.switchToApp(taskId, componentName, packageName, zeroAnim, restoreDelayMs)
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku switchToApp failed: ${t.message}")
            service = null
            ensureBoundIfPermitted()
            false
        }
    }

    fun getTaskThumbnail(taskId: Int, maxWidth: Int, maxHeight: Int): ByteArray? {
        if (taskId <= 0) return null
        val svc = getAliveService() ?: return null
        return try {
            svc.getTaskThumbnail(taskId, maxWidth, maxHeight)
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku getTaskThumbnail($taskId) failed: ${t.message}")
            null
        }
    }

    fun getDiagnostics(): String {
        val svc = getAliveService() ?: return "shizuku=${getStatus()}"
        return try {
            svc.diagnostics
        } catch (t: Throwable) {
            "shizuku=error(${t.message})"
        }
    }

    private fun getAliveService(): ISwitcherService? {
        val svc = service
        if (svc != null && svc.asBinder().pingBinder()) return svc
        service = null
        ensureBoundIfPermitted()
        return null
    }

    private fun notifyStatusChanged() {
        val status = getStatus()
        val snapshot = synchronized(statusListeners) { statusListeners.toList() }
        for (l in snapshot) {
            l(status)
        }
    }
}
