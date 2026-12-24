package com.snapswitch.shizuku

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.util.Log
import com.snapswitch.BuildConfig
import com.snapswitch.ISwitcherService
import com.snapswitch.RecentTaskInfo
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages the Shizuku UserService connection exclusively on behalf of
 * [com.snapswitch.service.SnapSwitchAccessibilityService].
 *
 * Lifecycle contract:
 * - Shizuku binder listeners are registered and owned by SnapSwitchAccessibilityService.
 * - MainActivity only queries [getStatus] / [isShizukuRunning] / [hasPermission] and requests
 *   permission via [requestPermission]; it NEVER binds or unbinds UserService.
 * - Automatically rebinds SwitcherUserService with exponential backoff (500ms..30s) when
 *   [ServiceConnection.onServiceDisconnected] or a [RemoteException] occurs.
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

    internal const val INITIAL_BACKOFF_MS = 500L
    internal const val MAX_BACKOFF_MS = 30_000L

    @Volatile
    private var service: ISwitcherService? = null

    @Volatile
    private var isBinding: Boolean = false

    @Volatile
    private var daemonActive: Boolean = false

    @Volatile
    private var rebindAttempt: Int = 0

    @Volatile
    private var rebindScheduled: Boolean = false

    private const val INITIAL_ONE_SHOT_TIMEOUT_MS = 6_000L
    private const val ONE_SHOT_UNBIND_DELAY_MS = 2_500L

    private val initialized = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val statusListeners = LinkedHashSet<(Status) -> Unit>()
    private val pendingOneShotTasks = ArrayList<Pair<(ISwitcherService) -> Boolean, (Boolean) -> Unit>>()

    private val delayedUnbindRunnable = Runnable {
        if (!daemonActive && synchronized(pendingOneShotTasks) { pendingOneShotTasks.isEmpty() }) {
            unbind()
        }
    }

    private val oneShotTimeoutRunnable = Runnable {
        flushPendingOneShotTasksFailed("bind_timeout")
    }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        onBinderReceived()
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        onBinderDead()
    }

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            onPermissionResult(requestCode, grantResult)
        }

    private val rebindRunnable = Runnable {
        rebindScheduled = false
        if (daemonActive) {
            ensureBoundIfPermitted()
        }
    }

    fun ensureInitialized() {
        if (!initialized.compareAndSet(false, true)) return
        try {
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
            Log.i(TAG, "ShizukuBridge process-wide listeners registered")
        } catch (t: Throwable) {
            initialized.set(false)
            Log.w(TAG, "ShizukuBridge.ensureInitialized failed: ${t.message}")
        }
    }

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
            cancelScheduledRebind()
            if (binder != null && binder.pingBinder()) {
                val bound = ISwitcherService.Stub.asInterface(binder)
                service = bound
                rebindAttempt = 0
                Log.i(TAG, "SwitcherUserService bound")
                drainPendingOneShotTasks(bound)
            } else {
                service = null
                flushPendingOneShotTasksFailed("null_or_dead_binder")
                scheduleRebindWithBackoff("null_or_dead_binder")
            }
            notifyStatusChanged()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBinding = false
            service = null
            Log.w(TAG, "SwitcherUserService disconnected; scheduling backoff rebind")
            notifyStatusChanged()
            scheduleRebindWithBackoff("onServiceDisconnected")
        }
    }

    fun setDaemonActive(active: Boolean) {
        daemonActive = active
        if (active) {
            mainHandler.removeCallbacks(delayedUnbindRunnable)
            rebindAttempt = 0
            ensureBoundIfPermitted()
        } else {
            cancelScheduledRebind()
        }
        notifyStatusChanged()
    }

    fun isDaemonActive(): Boolean = daemonActive

    fun onBinderReceived() {
        Log.i(TAG, "Shizuku binder received (daemonActive=$daemonActive)")
        rebindAttempt = 0
        cancelScheduledRebind()
        if (daemonActive) {
            ensureBoundIfPermitted()
        }
        notifyStatusChanged()
    }

    fun onBinderDead() {
        Log.w(TAG, "Shizuku binder dead")
        service = null
        isBinding = false
        cancelScheduledRebind()
        flushPendingOneShotTasksFailed("binder_dead")
        notifyStatusChanged()
    }

    fun onPermissionResult(requestCode: Int, grantResult: Int) {
        if (requestCode == REQUEST_CODE_SHIZUKU && grantResult == PackageManager.PERMISSION_GRANTED) {
            rebindAttempt = 0
            val hasPending = synchronized(pendingOneShotTasks) { pendingOneShotTasks.isNotEmpty() }
            if (daemonActive || hasPending) {
                bindInternal(allowWhenDaemonInactive = hasPending)
            }
        } else if (requestCode == REQUEST_CODE_SHIZUKU) {
            flushPendingOneShotTasksFailed("permission_denied")
        }
        notifyStatusChanged()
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
                if (daemonActive) {
                    ensureBoundIfPermitted()
                }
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
        bindInternal(allowWhenDaemonInactive = false)
    }

    private fun bindInternal(allowWhenDaemonInactive: Boolean) {
        if ((!daemonActive && !allowWhenDaemonInactive) || !hasPermission()) return
        val existing = service
        if (existing != null && existing.asBinder().pingBinder()) return
        if (isBinding) return

        cancelScheduledRebind()
        isBinding = true
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        } catch (t: Throwable) {
            isBinding = false
            Log.w(TAG, "bindUserService failed: ${t.message}")
            if (allowWhenDaemonInactive) {
                flushPendingOneShotTasksFailed("bind_exception")
            }
            scheduleRebindWithBackoff("bind_exception")
        }
        notifyStatusChanged()
    }

    fun ensureAccessibilityAndPersistence(
        packageName: String,
        serviceComponent: String,
        enableOrRestart: Boolean
    ): Boolean {
        val svc = getAliveService() ?: return false
        return try {
            svc.ensureAccessibilityAndPersistence(packageName, serviceComponent, enableOrRestart)
        } catch (re: RemoteException) {
            handleRemoteFailure("ensureAccessibilityAndPersistence", re)
            false
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku ensureAccessibilityAndPersistence failed: ${t.message}")
            false
        }
    }

    /**
     * Runs [ensureAccessibilityAndPersistence] even when SnapSwitchAccessibilityService is
     * currently dead/disabled (daemonActive == false), binding SwitcherUserService transiently
     * and scheduling a delayed unbind if the accessibility daemon doesn't take over within 2.5s.
     */
    fun ensureAccessibilityAndPersistenceAsync(
        packageName: String,
        serviceComponent: String,
        enableOrRestart: Boolean,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        if (!hasPermission()) {
            mainHandler.post { onComplete?.invoke(false) }
            return
        }
        val task: (ISwitcherService) -> Boolean = { svc ->
            svc.ensureAccessibilityAndPersistence(packageName, serviceComponent, enableOrRestart)
        }
        val callback: (Boolean) -> Unit = { ok ->
            mainHandler.post { onComplete?.invoke(ok) }
        }
        val existing = service
        if (existing != null && existing.asBinder().pingBinder()) {
            Thread({
                val ok = try {
                    task(existing)
                } catch (re: RemoteException) {
                    handleRemoteFailure("ensureAccessibilityAndPersistenceAsync", re)
                    false
                } catch (t: Throwable) {
                    Log.w(TAG, "One-shot Shizuku heal failed: ${t.message}")
                    false
                }
                callback(ok)
            }, "SnapSwitch-ShizukuHeal").apply { isDaemon = true }.start()
            return
        }

        mainHandler.removeCallbacks(delayedUnbindRunnable)
        synchronized(pendingOneShotTasks) {
            pendingOneShotTasks.add(task to callback)
        }
        mainHandler.removeCallbacks(oneShotTimeoutRunnable)
        mainHandler.postDelayed(oneShotTimeoutRunnable, INITIAL_ONE_SHOT_TIMEOUT_MS)
        bindInternal(allowWhenDaemonInactive = true)
    }

    private fun drainPendingOneShotTasks(bound: ISwitcherService) {
        val batch = synchronized(pendingOneShotTasks) {
            if (pendingOneShotTasks.isEmpty()) return
            ArrayList(pendingOneShotTasks).also { pendingOneShotTasks.clear() }
        }
        mainHandler.removeCallbacks(oneShotTimeoutRunnable)
        Thread({
            for ((task, cb) in batch) {
                val ok = try {
                    task(bound)
                } catch (re: RemoteException) {
                    handleRemoteFailure("oneShotTask", re)
                    false
                } catch (t: Throwable) {
                    Log.w(TAG, "One-shot Shizuku task error: ${t.message}")
                    false
                }
                cb(ok)
            }
            if (!daemonActive) {
                mainHandler.removeCallbacks(delayedUnbindRunnable)
                mainHandler.postDelayed(delayedUnbindRunnable, ONE_SHOT_UNBIND_DELAY_MS)
            }
        }, "SnapSwitch-ShizukuHealBatch").apply { isDaemon = true }.start()
    }

    private fun flushPendingOneShotTasksFailed(reason: String) {
        val batch = synchronized(pendingOneShotTasks) {
            if (pendingOneShotTasks.isEmpty()) return
            ArrayList(pendingOneShotTasks).also { pendingOneShotTasks.clear() }
        }
        mainHandler.removeCallbacks(oneShotTimeoutRunnable)
        Log.w(TAG, "Flushing ${batch.size} one-shot Shizuku task(s) as failed ($reason)")
        for ((_, cb) in batch) {
            cb(false)
        }
    }

    fun unbind() {
        cancelScheduledRebind()
        rebindAttempt = 0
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
        } catch (re: RemoteException) {
            handleRemoteFailure("getRecentTasks", re)
            null
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku getRecentTasks failed: ${t.message}")
            null
        }
    }

    fun prepareZeroAnim(maxHoldMs: Int = 8000) {
        val svc = getFastService() ?: return
        try {
            svc.prepareZeroAnim(maxHoldMs)
        } catch (re: RemoteException) {
            handleRemoteFailure("prepareZeroAnim", re)
        } catch (_: Throwable) {
        }
    }

    fun cancelZeroAnim() {
        val svc = getFastService() ?: return
        try {
            svc.cancelZeroAnim()
        } catch (re: RemoteException) {
            handleRemoteFailure("cancelZeroAnim", re)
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
        val svc = getFastService() ?: return false
        return try {
            svc.switchToApp(taskId, componentName, packageName, zeroAnim, restoreDelayMs)
        } catch (re: RemoteException) {
            handleRemoteFailure("switchToApp", re)
            false
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku switchToApp failed: ${t.message}")
            false
        }
    }

    fun removeTask(taskId: Int, packageName: String): Boolean {
        val svc = getFastService() ?: return false
        return try {
            svc.removeTask(taskId, packageName)
        } catch (re: RemoteException) {
            handleRemoteFailure("removeTask($taskId)", re)
            false
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku removeTask($taskId) failed: ${t.message}")
            false
        }
    }

    fun getTaskSnapshotBuffer(taskId: Int): HardwareBuffer? {
        if (taskId <= 0) return null
        val svc = getAliveService() ?: return null
        return try {
            svc.getTaskSnapshotBuffer(taskId)
        } catch (re: RemoteException) {
            handleRemoteFailure("getTaskSnapshotBuffer($taskId)", re)
            null
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku getTaskSnapshotBuffer($taskId) failed: ${t.message}")
            null
        }
    }

    fun getTaskThumbnail(taskId: Int, maxWidth: Int, maxHeight: Int): ByteArray? {
        if (taskId <= 0) return null
        val svc = getAliveService() ?: return null
        return try {
            svc.getTaskThumbnail(taskId, maxWidth, maxHeight)
        } catch (re: RemoteException) {
            handleRemoteFailure("getTaskThumbnail($taskId)", re)
            null
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku getTaskThumbnail($taskId) failed: ${t.message}")
            null
        }
    }

    fun getDiagnostics(): String {
        val svc = getAliveService() ?: return "shizuku=${getStatus()} daemon=$daemonActive backoff=$rebindAttempt"
        return try {
            svc.diagnostics
        } catch (re: RemoteException) {
            handleRemoteFailure("getDiagnostics", re)
            "shizuku=remote_error(${re.message})"
        } catch (t: Throwable) {
            "shizuku=error(${t.message})"
        }
    }

    fun computeBackoffDelayMs(attempt: Int): Long {
        val clampedAttempt = attempt.coerceIn(0, 10)
        val raw = INITIAL_BACKOFF_MS shl clampedAttempt
        return raw.coerceAtMost(MAX_BACKOFF_MS)
    }

    private fun handleRemoteFailure(op: String, re: RemoteException) {
        Log.w(TAG, "Shizuku $op RemoteException: ${re.message}")
        service = null
        isBinding = false
        notifyStatusChanged()
        scheduleRebindWithBackoff("remote_exception:$op")
    }

    private fun scheduleRebindWithBackoff(reason: String) {
        if (!daemonActive || !hasPermission()) return
        if (rebindScheduled || isBinding) return
        val delayMs = computeBackoffDelayMs(rebindAttempt)
        rebindAttempt = (rebindAttempt + 1).coerceAtMost(10)
        rebindScheduled = true
        Log.i(TAG, "Scheduling SwitcherUserService rebind in ${delayMs}ms (attempt=$rebindAttempt reason=$reason)")
        mainHandler.removeCallbacks(rebindRunnable)
        mainHandler.postDelayed(rebindRunnable, delayMs)
    }

    private fun cancelScheduledRebind() {
        rebindScheduled = false
        mainHandler.removeCallbacks(rebindRunnable)
    }

    private fun getFastService(): ISwitcherService? {
        val svc = service
        if (svc != null) return svc
        if (daemonActive && !rebindScheduled) {
            ensureBoundIfPermitted()
        }
        return null
    }

    private fun getAliveService(): ISwitcherService? {
        val svc = service
        if (svc != null && svc.asBinder().pingBinder()) return svc
        if (svc != null) {
            service = null
            notifyStatusChanged()
            scheduleRebindWithBackoff("dead_binder_ping")
        } else if (daemonActive && !rebindScheduled) {
            ensureBoundIfPermitted()
        }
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
