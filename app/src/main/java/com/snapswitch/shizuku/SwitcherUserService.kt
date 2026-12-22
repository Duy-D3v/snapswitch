package com.snapswitch.shizuku

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.annotation.Keep
import com.snapswitch.ISwitcherService
import com.snapswitch.RecentTaskInfo
import com.snapswitch.core.RecentsParser
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running in shell UID (2000).
 * Uses direct Binder reflection into IActivityTaskManager / IActivityManager
 * with automatic fallback to `dumpsys activity recents` and `cmd activity start-activity`.
 */
@Keep
class SwitcherUserService : ISwitcherService.Stub {

    private val appContext: Context?

    private val animLock = Any()
    private val restoreExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SnapSwitch-AnimRestore").apply { isDaemon = true }
    }

    private var restoreFuture: ScheduledFuture<*>? = null
    private var savedWindowScale: String? = null
    private var savedTransitionScale: String? = null
    private var animZeroedByUs: Boolean = false

    @Volatile
    private var lastRecentsSource: String = "none"

    @Volatile
    private var lastSwitchMethod: String = "none"

    @Keep
    constructor() : super() {
        this.appContext = null
        initHiddenApiBypass()
    }

    @Keep
    constructor(context: Context) : super() {
        this.appContext = context.applicationContext ?: context
        initHiddenApiBypass()
    }

    private fun initHiddenApiBypass() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                HiddenApiBypass.addHiddenApiExemptions("")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "HiddenApiBypass init warning: ${t.message}")
        }
    }

    override fun destroy() {
        restoreAnimationsImmediately()
        restoreExecutor.shutdownNow()
        exitProcess(0)
    }

    override fun getRecentTasks(maxCount: Int): List<RecentTaskInfo> {
        val target = maxCount.coerceIn(1, 20)

        // Primary: Binder reflection into IActivityTaskManager / IActivityManager
        val binderTasks = fetchRecentTasksViaBinder(target)
        if (binderTasks.isNotEmpty()) {
            lastRecentsSource = "binder"
            return binderTasks
        }

        // Fallback: Parse `dumpsys activity recents`
        val dumpsysOut = runShellCommand(arrayOf("dumpsys", "activity", "recents"))
        if (!dumpsysOut.isNullOrBlank()) {
            val parsed = RecentsParser.parse(dumpsysOut, target)
            if (parsed.isNotEmpty()) {
                lastRecentsSource = "dumpsys"
                return parsed
            }
        }

        lastRecentsSource = "empty"
        return emptyList()
    }

    override fun switchToApp(
        taskId: Int,
        componentName: String?,
        packageName: String?,
        zeroAnim: Boolean,
        restoreDelayMs: Int
    ): Boolean {
        val pkg = packageName.orEmpty().trim()
        val cmp = componentName.orEmpty().trim()

        if (zeroAnim) {
            beginZeroAnimWindow(restoreDelayMs.coerceIn(100, 1500))
        }

        // Primary: moveTaskToFront via IActivityTaskManager / IActivityManager Binder reflection
        if (taskId > 0 && moveTaskToFrontViaBinder(taskId)) {
            lastSwitchMethod = "binder:moveTaskToFront"
            return true
        }

        // Fallback 1: cmd activity start-activity -n <component>
        if (cmp.isNotBlank() && cmp.contains('/')) {
            if (startComponentViaCmd(cmp)) {
                lastSwitchMethod = "cmd:component"
                return true
            }
        }

        // Fallback 2: resolve main launcher activity via cmd package resolve-activity --brief <pkg>
        if (pkg.isNotBlank()) {
            val resolved = resolveLauncherComponentViaCmd(pkg)
            if (!resolved.isNullOrBlank() && startComponentViaCmd(resolved)) {
                lastSwitchMethod = "cmd:resolved"
                return true
            }
        }

        lastSwitchMethod = "failed"
        return false
    }

    override fun getDiagnostics(): String {
        val winScale = readGlobalSetting(KEY_WINDOW_ANIM)
        val transScale = readGlobalSetting(KEY_TRANSITION_ANIM)
        return "uid=${android.os.Process.myUid()} sdk=${Build.VERSION.SDK_INT} " +
            "lastRecents=$lastRecentsSource lastSwitch=$lastSwitchMethod " +
            "winAnim=$winScale transAnim=$transScale animZeroed=$animZeroedByUs"
    }

    // -------------------------------------------------------------------------
    // Primary Binder Reflection: getRecentTasks
    // -------------------------------------------------------------------------

    @SuppressLint("PrivateApi")
    private fun fetchRecentTasksViaBinder(maxCount: Int): List<RecentTaskInfo> {
        val fetchLimit = (maxCount * 3).coerceAtLeast(24)

        // 1. Try IActivityTaskManager (Android 10–16)
        try {
            val atm = getActivityTaskManagerService()
            if (atm != null) {
                val rawList = invokeGetRecentTasks(atm, fetchLimit)
                val mapped = mapAndroidRecentTasks(rawList, maxCount)
                if (mapped.isNotEmpty()) return mapped
            }
        } catch (t: Throwable) {
            Log.w(TAG, "IActivityTaskManager.getRecentTasks failed: ${t.message}")
        }

        // 2. Try IActivityManager fallback
        try {
            val am = getActivityManagerService()
            if (am != null) {
                val rawList = invokeGetRecentTasks(am, fetchLimit)
                val mapped = mapAndroidRecentTasks(rawList, maxCount)
                if (mapped.isNotEmpty()) return mapped
            }
        } catch (t: Throwable) {
            Log.w(TAG, "IActivityManager.getRecentTasks failed: ${t.message}")
        }

        return emptyList()
    }

    @SuppressLint("PrivateApi", "BlockedPrivateApi")
    private fun getActivityTaskManagerService(): Any? {
        // Attempt ActivityTaskManager.getService() first
        try {
            val atmClass = Class.forName("android.app.ActivityTaskManager")
            val getService = atmClass.getDeclaredMethod("getService")
            getService.isAccessible = true
            val svc = getService.invoke(null)
            if (svc != null) return svc
        } catch (_: Throwable) {
        }

        // Fallback via ServiceManager.getService("activity_task")
        return try {
            val binder = getSystemServiceBinder("activity_task") ?: return null
            val stub = Class.forName("android.app.IActivityTaskManager\$Stub")
            val asInterface = stub.getDeclaredMethod("asInterface", IBinder::class.java)
            asInterface.invoke(null, binder)
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("PrivateApi", "BlockedPrivateApi")
    private fun getActivityManagerService(): Any? {
        return try {
            val binder = getSystemServiceBinder("activity") ?: return null
            val stub = Class.forName("android.app.IActivityManager\$Stub")
            val asInterface = stub.getDeclaredMethod("asInterface", IBinder::class.java)
            asInterface.invoke(null, binder)
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("PrivateApi", "BlockedPrivateApi")
    private fun getSystemServiceBinder(name: String): IBinder? {
        val sm = Class.forName("android.os.ServiceManager")
        val getService = sm.getDeclaredMethod("getService", String::class.java)
        return getService.invoke(null, name) as? IBinder
    }

    private fun invokeGetRecentTasks(service: Any, maxNum: Int): List<*> {
        // flags = ActivityManager.RECENT_IGNORE_UNAVAILABLE (0x2)
        val flags = ActivityManager.RECENT_IGNORE_UNAVAILABLE
        val userId = 0

        val methods = service.javaClass.methods.filter { it.name == "getRecentTasks" }
        for (method in methods) {
            val params = method.parameterTypes
            val result = try {
                when {
                    params.size == 3 &&
                        params[0] == Int::class.javaPrimitiveType &&
                        params[1] == Int::class.javaPrimitiveType &&
                        params[2] == Int::class.javaPrimitiveType -> {
                        method.invoke(service, maxNum, flags, userId)
                    }

                    params.size == 2 &&
                        params[0] == Int::class.javaPrimitiveType &&
                        params[1] == Int::class.javaPrimitiveType -> {
                        method.invoke(service, maxNum, flags)
                    }

                    else -> null
                }
            } catch (_: Throwable) {
                null
            } ?: continue

            if (result is List<*>) return result
            // Unwrap ParceledListSlice.getList()
            try {
                val getList = result.javaClass.getMethod("getList")
                val unwrapped = getList.invoke(result)
                if (unwrapped is List<*>) return unwrapped
            } catch (_: Throwable) {
            }
        }
        return emptyList<Any>()
    }

    private fun mapAndroidRecentTasks(rawTasks: List<*>, maxCount: Int): List<RecentTaskInfo> {
        val out = ArrayList<RecentTaskInfo>(maxCount)
        val seenPackages = HashSet<String>(maxCount * 2)

        for (item in rawTasks) {
            if (out.size >= maxCount) break
            val task = item as? ActivityManager.RecentTaskInfo ?: continue

            val taskId = extractTaskId(task)
            val component: ComponentName? = extractBestComponent(task)
            val pkg = component?.packageName
                ?: task.baseIntent?.`package`
                ?: continue

            if (pkg in RecentsParser.DEFAULT_EXCLUDED_PACKAGES) continue
            if (!seenPackages.add(pkg)) continue

            val cmpString = component?.flattenToShortString().orEmpty()
            val lastActive = extractLastActiveTime(task)

            out.add(
                RecentTaskInfo(
                    taskId = taskId,
                    packageName = pkg,
                    componentName = cmpString,
                    lastActiveTime = lastActive
                )
            )
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun extractTaskId(task: ActivityManager.RecentTaskInfo): Int {
        // taskId is public since API 29; persistentId/id as fallback
        return try {
            val idField = task.javaClass.getField("taskId")
            val v = idField.getInt(task)
            if (v > 0) v else task.persistentId
        } catch (_: Throwable) {
            if (task.id > 0) task.id else task.persistentId
        }
    }

    private fun extractBestComponent(task: ActivityManager.RecentTaskInfo): ComponentName? {
        return task.topActivity
            ?: readComponentField(task, "realActivity")
            ?: task.origActivity
            ?: task.baseIntent?.component
    }

    private fun readComponentField(obj: Any, fieldName: String): ComponentName? {
        return try {
            val field = obj.javaClass.getField(fieldName)
            field.get(obj) as? ComponentName
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractLastActiveTime(task: ActivityManager.RecentTaskInfo): Long {
        return try {
            val field = task.javaClass.getField("lastActiveTime")
            field.getLong(task)
        } catch (_: Throwable) {
            0L
        }
    }

    // -------------------------------------------------------------------------
    // Primary Binder Reflection: moveTaskToFront
    // -------------------------------------------------------------------------

    private fun moveTaskToFrontViaBinder(taskId: Int): Boolean {
        val options = createNoAnimOptionsBundle()

        // 1. Try IActivityTaskManager.moveTaskToFront(IApplicationThread, String, int, int, Bundle)
        try {
            val atm = getActivityTaskManagerService()
            if (atm != null && invokeMoveTaskToFront(atm, taskId, options)) {
                return true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "IActivityTaskManager.moveTaskToFront failed: ${t.message}")
        }

        // 2. Try IActivityManager.moveTaskToFront(...)
        try {
            val am = getActivityManagerService()
            if (am != null && invokeMoveTaskToFront(am, taskId, options)) {
                return true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "IActivityManager.moveTaskToFront failed: ${t.message}")
        }

        return false
    }

    private fun invokeMoveTaskToFront(service: Any, taskId: Int, options: Bundle): Boolean {
        val methods = service.javaClass.methods.filter { it.name == "moveTaskToFront" }
        for (method in methods) {
            val params = method.parameterTypes
            try {
                when {
                    // Android 10-16: moveTaskToFront(IApplicationThread caller, String callingPackage, int taskId, int flags, Bundle options)
                    params.size == 5 &&
                        params[1] == String::class.java &&
                        params[2] == Int::class.javaPrimitiveType &&
                        params[3] == Int::class.javaPrimitiveType &&
                        params[4] == Bundle::class.java -> {
                        method.invoke(service, null, "com.android.shell", taskId, 0, options)
                        return true
                    }

                    // Older signature: moveTaskToFront(int taskId, int flags, Bundle options)
                    params.size == 3 &&
                        params[0] == Int::class.javaPrimitiveType &&
                        params[1] == Int::class.javaPrimitiveType &&
                        params[2] == Bundle::class.java -> {
                        method.invoke(service, taskId, 0, options)
                        return true
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "moveTaskToFront(${params.size} args) threw: ${t.cause?.message ?: t.message}")
            }
        }
        return false
    }

    private fun createNoAnimOptionsBundle(): Bundle {
        val ctx = appContext
        if (ctx != null) {
            try {
                return ActivityOptions.makeCustomAnimation(ctx, 0, 0).toBundle()
            } catch (_: Throwable) {
            }
        }
        return Bundle().apply {
            putInt("android:activity.animType", 1) // ANIM_CUSTOM
            putInt("android:activity.animEnterRes", 0)
            putInt("android:activity.animExitRes", 0)
        }
    }

    // -------------------------------------------------------------------------
    // Shell Fallbacks (`cmd activity` & `cmd package`)
    // -------------------------------------------------------------------------

    private fun startComponentViaCmd(componentName: String): Boolean {
        val out = runShellCommand(
            arrayOf(
                "cmd", "activity", "start-activity",
                "--user", "0",
                "-n", componentName,
                "--activity-no-animation",
                "--activity-reorder-to-front"
            )
        )
        return out != null && !out.contains("Error:", ignoreCase = true)
    }

    private fun resolveLauncherComponentViaCmd(packageName: String): String? {
        val out = runShellCommand(
            arrayOf("cmd", "package", "resolve-activity", "--brief", packageName)
        ) ?: return null
        return out.lineSequence()
            .map { it.trim() }
            .lastOrNull { it.contains('/') && !it.startsWith("No activity", ignoreCase = true) }
    }

    private fun runShellCommand(cmd: Array<String>): String? {
        var process: Process? = null
        return try {
            process = ProcessBuilder(*cmd)
                .redirectErrorStream(true)
                .start()
            val output = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    output.append(line).append('\n')
                    line = reader.readLine()
                }
            }
            process.waitFor(3, TimeUnit.SECONDS)
            output.toString()
        } catch (t: Throwable) {
            Log.w(TAG, "Shell cmd ${cmd.firstOrNull()} failed: ${t.message}")
            null
        } finally {
            try {
                process?.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    // -------------------------------------------------------------------------
    // Zero-Animation Window/Transition Scale Management
    // -------------------------------------------------------------------------

    private fun beginZeroAnimWindow(restoreDelayMs: Int) {
        synchronized(animLock) {
            restoreFuture?.cancel(false)
            restoreFuture = null

            if (!animZeroedByUs) {
                val origWin = readGlobalSetting(KEY_WINDOW_ANIM)
                val origTrans = readGlobalSetting(KEY_TRANSITION_ANIM)

                val winIsZero = isZeroScale(origWin)
                val transIsZero = isZeroScale(origTrans)

                // If both are already 0, never touch or overwrite them
                if (winIsZero && transIsZero) {
                    savedWindowScale = null
                    savedTransitionScale = null
                    animZeroedByUs = false
                    return
                }

                savedWindowScale = if (winIsZero) null else (origWin ?: "1.0")
                savedTransitionScale = if (transIsZero) null else (origTrans ?: "1.0")

                if (savedWindowScale != null) {
                    writeGlobalSetting(KEY_WINDOW_ANIM, "0")
                }
                if (savedTransitionScale != null) {
                    writeGlobalSetting(KEY_TRANSITION_ANIM, "0")
                }
                animZeroedByUs = true
            }

            restoreFuture = restoreExecutor.schedule(
                { restoreAnimationsImmediately() },
                restoreDelayMs.toLong(),
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun restoreAnimationsImmediately() {
        synchronized(animLock) {
            restoreFuture?.cancel(false)
            restoreFuture = null
            if (!animZeroedByUs) return

            savedWindowScale?.let { writeGlobalSetting(KEY_WINDOW_ANIM, it) }
            savedTransitionScale?.let { writeGlobalSetting(KEY_TRANSITION_ANIM, it) }
            savedWindowScale = null
            savedTransitionScale = null
            animZeroedByUs = false
        }
    }

    private fun isZeroScale(value: String?): Boolean {
        val parsed = value?.trim()?.toFloatOrNull() ?: return false
        return parsed == 0f
    }

    private fun readGlobalSetting(key: String): String? {
        appContext?.contentResolver?.let { cr ->
            try {
                return Settings.Global.getString(cr, key)
            } catch (_: Throwable) {
            }
        }
        val out = runShellCommand(arrayOf("settings", "get", "global", key))?.trim()
        return if (out.isNullOrEmpty() || out == "null") null else out
    }

    private fun writeGlobalSetting(key: String, value: String) {
        appContext?.contentResolver?.let { cr ->
            try {
                if (Settings.Global.putString(cr, key, value)) return
            } catch (_: Throwable) {
            }
        }
        runShellCommand(arrayOf("settings", "put", "global", key, value))
    }

    companion object {
        private const val TAG = "SnapSwitchUserSvc"
        private const val KEY_WINDOW_ANIM = Settings.Global.WINDOW_ANIMATION_SCALE
        private const val KEY_TRANSITION_ANIM = Settings.Global.TRANSITION_ANIMATION_SCALE
    }
}
