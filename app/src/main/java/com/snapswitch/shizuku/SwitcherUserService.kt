package com.snapswitch.shizuku

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.annotation.Keep
import com.snapswitch.ISwitcherService
import com.snapswitch.RecentTaskInfo
import com.snapswitch.core.RecentsParser
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running in shell UID (2000).
 *
 * Sub-50ms switching design:
 * - Caches IActivityTaskManager, IActivityManager, IWindowManager Binder proxies and
 *   reflected Method handles ONCE at startup (zero reflection/lookup overhead on switch).
 * - Uses direct IWindowManager.getAnimationScales / setAnimationScales Binder IPC (~0.5ms)
 *   instead of spawning `settings` subprocesses (~160ms).
 * - Supports `oneway prepareZeroAnim()` on HUD open so animation scales are ALREADY 0
 *   before Alt is released.
 * - Switches via cached `moveTaskToFront` -> `startActivityFromRecents` Binder IPC (~2-10ms),
 *   falling back to `cmd activity start-activity` only if Binder fails or taskId <= 0.
 * - Fetches full recent task list using RECENT_WITH_EXCLUDED + baseActivity extraction +
 *   automatic `dumpsys activity recents` supplement if Binder returns fewer tasks than requested.
 */
@Keep
class SwitcherUserService : ISwitcherService.Stub {

    private val appContext: Context?

    private val animLock = Any()
    private val restoreExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SnapSwitch-AnimRestore").apply { isDaemon = true }
    }

    private var restoreFuture: ScheduledFuture<*>? = null
    private var savedScales: FloatArray? = null
    private var savedWindowScaleStr: String? = null
    private var savedTransitionScaleStr: String? = null
    private var animZeroedByUs: Boolean = false
    private var animZeroedViaWm: Boolean = false

    // Cached Binder proxies & Method handles (zero reflection overhead on hot path)
    @Volatile private var atmService: Any? = null
    @Volatile private var atmMoveTaskMethod: Method? = null
    @Volatile private var atmStartFromRecentsMethod: Method? = null
    @Volatile private var atmGetRecentTasksMethod: Method? = null

    @Volatile private var amService: Any? = null
    @Volatile private var amMoveTaskMethod: Method? = null
    @Volatile private var amGetRecentTasksMethod: Method? = null

    @Volatile private var wmService: Any? = null
    @Volatile private var wmGetAnimScalesMethod: Method? = null
    @Volatile private var wmSetAnimScalesMethod: Method? = null

    private val noAnimOptionsBundle: Bundle by lazy { createNoAnimOptionsBundle() }

    @Volatile private var lastRecentsSource: String = "none"
    @Volatile private var lastSwitchMethod: String = "none"
    @Volatile private var lastSwitchMs: Long = -1L

    @Keep
    constructor() : super() {
        this.appContext = null
        initRuntime()
    }

    @Keep
    constructor(context: Context) : super() {
        this.appContext = context.applicationContext ?: context
        initRuntime()
    }

    private fun initRuntime() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                HiddenApiBypass.addHiddenApiExemptions("")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "HiddenApiBypass init warning: ${t.message}")
        }
        cacheSystemServices()
    }

    override fun destroy() {
        restoreAnimationsImmediately()
        restoreExecutor.shutdownNow()
        exitProcess(0)
    }

    override fun prepareZeroAnim(maxHoldMs: Int) {
        beginZeroAnimWindow(maxHoldMs.coerceIn(1000, 15000))
    }

    override fun cancelZeroAnim() {
        restoreAnimationsImmediately()
    }

    override fun getRecentTasks(maxCount: Int): List<RecentTaskInfo> {
        val target = maxCount.coerceIn(1, 30)

        // Primary: Cached Binder IPC with RECENT_WITH_EXCLUDED
        val binderTasks = fetchRecentTasksViaBinder(target)

        // If Binder returned enough tasks, return immediately (~1-2ms)
        if (binderTasks.size >= target) {
            lastRecentsSource = "binder"
            return binderTasks
        }

        // Supplement with `dumpsys activity recents` if Binder returned fewer tasks
        // (handles HyperOS/MIUI Binder filtering or multi-user/freeform tasks)
        val dumpsysOut = runShellCommand(arrayOf("dumpsys", "activity", "recents"))
        if (!dumpsysOut.isNullOrBlank()) {
            val dumpsysTasks = RecentsParser.parse(dumpsysOut, target)
            if (binderTasks.isEmpty() && dumpsysTasks.isNotEmpty()) {
                lastRecentsSource = "dumpsys"
                return dumpsysTasks
            }
            if (dumpsysTasks.isNotEmpty()) {
                val merged = mergeUniqueTasks(binderTasks, dumpsysTasks, target)
                lastRecentsSource = if (merged.size > binderTasks.size) "binder+dumpsys" else "binder"
                return merged
            }
        }

        lastRecentsSource = if (binderTasks.isNotEmpty()) "binder" else "empty"
        return binderTasks
    }

    override fun switchToApp(
        taskId: Int,
        componentName: String?,
        packageName: String?,
        zeroAnim: Boolean,
        restoreDelayMs: Int
    ): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        val pkg = packageName.orEmpty().trim()
        val cmp = componentName.orEmpty().trim()

        if (zeroAnim) {
            beginZeroAnimWindow(restoreDelayMs.coerceIn(30, 1500))
        }

        // Primary: cached moveTaskToFront via IActivityTaskManager / IActivityManager (~1-4ms)
        if (taskId > 0 && moveTaskToFrontViaBinder(taskId)) {
            lastSwitchMethod = "binder:moveTaskToFront"
            lastSwitchMs = SystemClock.elapsedRealtime() - t0
            return true
        }

        // Secondary: cached startActivityFromRecents via IActivityTaskManager (~2-8ms, works for cold/evicted tasks)
        if (taskId > 0 && startActivityFromRecentsViaBinder(taskId)) {
            lastSwitchMethod = "binder:startFromRecents"
            lastSwitchMs = SystemClock.elapsedRealtime() - t0
            return true
        }

        // Tertiary fallback: cmd activity start-activity -n <component>
        if (cmp.isNotBlank() && cmp.contains('/')) {
            if (startComponentViaCmd(cmp)) {
                lastSwitchMethod = "cmd:component"
                lastSwitchMs = SystemClock.elapsedRealtime() - t0
                return true
            }
        }

        // Last resort: resolve main launcher activity
        if (pkg.isNotBlank()) {
            val resolved = resolveLauncherComponentViaCmd(pkg)
            if (!resolved.isNullOrBlank() && startComponentViaCmd(resolved)) {
                lastSwitchMethod = "cmd:resolved"
                lastSwitchMs = SystemClock.elapsedRealtime() - t0
                return true
            }
        }

        lastSwitchMethod = "failed"
        lastSwitchMs = SystemClock.elapsedRealtime() - t0
        return false
    }

    override fun getDiagnostics(): String {
        val wmScales = readAnimationScalesViaWm()?.joinToString(",") { "%.1f".format(it) } ?: "n/a"
        return "uid=${android.os.Process.myUid()} sdk=${Build.VERSION.SDK_INT} " +
            "recents=$lastRecentsSource switch=$lastSwitchMethod(${lastSwitchMs}ms) " +
            "wm=${wmService != null} scales=[$wmScales] zeroed=$animZeroedByUs"
    }

    // -------------------------------------------------------------------------
    // One-Time Binder Proxy & Reflection Caching
    // -------------------------------------------------------------------------

    @SuppressLint("PrivateApi", "BlockedPrivateApi")
    private fun cacheSystemServices() {
        // 1. IActivityTaskManager
        val atm = resolveActivityTaskManagerService()
        if (atm != null) {
            atmService = atm
            atmMoveTaskMethod = findMoveTaskToFrontMethod(atm)
            atmStartFromRecentsMethod = findStartActivityFromRecentsMethod(atm)
            atmGetRecentTasksMethod = findGetRecentTasksMethod(atm)
        }

        // 2. IActivityManager
        val am = resolveActivityManagerService()
        if (am != null) {
            amService = am
            amMoveTaskMethod = findMoveTaskToFrontMethod(am)
            amGetRecentTasksMethod = findGetRecentTasksMethod(am)
        }

        // 3. IWindowManager (for ~0.5ms animation scale control)
        val wm = resolveWindowManagerService()
        if (wm != null) {
            wmService = wm
            wmGetAnimScalesMethod = try {
                wm.javaClass.getMethod("getAnimationScales")
            } catch (_: Throwable) {
                null
            }
            wmSetAnimScalesMethod = try {
                wm.javaClass.getMethod("setAnimationScales", FloatArray::class.java)
            } catch (_: Throwable) {
                null
            }
        }
    }

    @SuppressLint("PrivateApi", "BlockedPrivateApi")
    private fun resolveActivityTaskManagerService(): Any? {
        try {
            val atmClass = Class.forName("android.app.ActivityTaskManager")
            val getService = atmClass.getDeclaredMethod("getService")
            getService.isAccessible = true
            val svc = getService.invoke(null)
            if (svc != null) return svc
        } catch (_: Throwable) {
        }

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
    private fun resolveActivityManagerService(): Any? {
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
    private fun resolveWindowManagerService(): Any? {
        return try {
            val binder = getSystemServiceBinder("window") ?: return null
            val stub = Class.forName("android.view.IWindowManager\$Stub")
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

    private fun findGetRecentTasksMethod(service: Any): Method? {
        val methods = service.javaClass.methods.filter { it.name == "getRecentTasks" }
        // Prefer 3-arg (maxNum, flags, userId), then 2-arg (maxNum, flags)
        return methods.firstOrNull { m ->
            val p = m.parameterTypes
            p.size == 3 &&
                p[0] == Int::class.javaPrimitiveType &&
                p[1] == Int::class.javaPrimitiveType &&
                p[2] == Int::class.javaPrimitiveType
        } ?: methods.firstOrNull { m ->
            val p = m.parameterTypes
            p.size == 2 &&
                p[0] == Int::class.javaPrimitiveType &&
                p[1] == Int::class.javaPrimitiveType
        }
    }

    private fun findMoveTaskToFrontMethod(service: Any): Method? {
        val methods = service.javaClass.methods.filter { it.name == "moveTaskToFront" }
        return methods.firstOrNull { m ->
            val p = m.parameterTypes
            p.size == 5 &&
                p[1] == String::class.java &&
                p[2] == Int::class.javaPrimitiveType &&
                p[3] == Int::class.javaPrimitiveType &&
                p[4] == Bundle::class.java
        } ?: methods.firstOrNull { m ->
            val p = m.parameterTypes
            p.size == 3 &&
                p[0] == Int::class.javaPrimitiveType &&
                p[1] == Int::class.javaPrimitiveType &&
                p[2] == Bundle::class.java
        }
    }

    private fun findStartActivityFromRecentsMethod(service: Any): Method? {
        return service.javaClass.methods.firstOrNull { m ->
            m.name == "startActivityFromRecents" &&
                m.parameterTypes.size == 2 &&
                m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                m.parameterTypes[1] == Bundle::class.java
        }
    }

    // -------------------------------------------------------------------------
    // Cached Binder: getRecentTasks (Full List)
    // -------------------------------------------------------------------------

    private fun fetchRecentTasksViaBinder(maxCount: Int): List<RecentTaskInfo> {
        val fetchLimit = (maxCount * 3).coerceAtLeast(50)

        // 1. Try cached IActivityTaskManager
        val atm = atmService
        val atmMethod = atmGetRecentTasksMethod
        if (atm != null && atmMethod != null) {
            val raw = invokeCachedGetRecentTasks(atm, atmMethod, fetchLimit)
            val mapped = mapAndroidRecentTasks(raw, maxCount)
            if (mapped.isNotEmpty()) return mapped
        }

        // 2. Try cached IActivityManager
        val am = amService
        val amMethod = amGetRecentTasksMethod
        if (am != null && amMethod != null) {
            val raw = invokeCachedGetRecentTasks(am, amMethod, fetchLimit)
            val mapped = mapAndroidRecentTasks(raw, maxCount)
            if (mapped.isNotEmpty()) return mapped
        }

        return emptyList()
    }

    private fun invokeCachedGetRecentTasks(service: Any, method: Method, maxNum: Int): List<*> {
        // RECENT_WITH_EXCLUDED (0x1) ensures apps with FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
        // or HyperOS floating/singleInstance windows are NOT hidden.
        val flags = ActivityManager.RECENT_WITH_EXCLUDED
        val userId = 0

        val result = try {
            when (method.parameterTypes.size) {
                3 -> method.invoke(service, maxNum, flags, userId)
                2 -> method.invoke(service, maxNum, flags)
                else -> null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "getRecentTasks threw: ${t.cause?.message ?: t.message}")
            null
        } ?: return emptyList<Any>()

        if (result is List<*>) return result
        return try {
            val getList = result.javaClass.getMethod("getList")
            (getList.invoke(result) as? List<*>) ?: emptyList<Any>()
        } catch (_: Throwable) {
            emptyList<Any>()
        }
    }

    private fun mapAndroidRecentTasks(rawTasks: List<*>, maxCount: Int): List<RecentTaskInfo> {
        val out = ArrayList<RecentTaskInfo>(maxCount)
        val seenPackages = HashSet<String>(maxCount * 2)

        for (item in rawTasks) {
            if (out.size >= maxCount) break
            val task = item as? ActivityManager.RecentTaskInfo ?: continue
            if (isHomeOrRecentsTask(task)) continue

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

    private fun mergeUniqueTasks(
        primary: List<RecentTaskInfo>,
        supplement: List<RecentTaskInfo>,
        maxCount: Int
    ): List<RecentTaskInfo> {
        val out = ArrayList<RecentTaskInfo>(maxCount)
        val seen = HashSet<String>(maxCount * 2)
        for (t in primary) {
            if (out.size >= maxCount) break
            if (seen.add(t.packageName)) out.add(t)
        }
        for (t in supplement) {
            if (out.size >= maxCount) break
            if (seen.add(t.packageName)) out.add(t)
        }
        return out
    }

    private fun isHomeOrRecentsTask(task: ActivityManager.RecentTaskInfo): Boolean {
        return try {
            val field = task.javaClass.getField("topActivityType")
            val type = field.getInt(task)
            // WindowConfiguration.ACTIVITY_TYPE_HOME = 2, ACTIVITY_TYPE_RECENTS = 3
            type == 2 || type == 3
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun extractTaskId(task: ActivityManager.RecentTaskInfo): Int {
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
            ?: task.baseActivity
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
    // Cached Binder: moveTaskToFront & startActivityFromRecents (< 5ms)
    // -------------------------------------------------------------------------

    private fun moveTaskToFrontViaBinder(taskId: Int): Boolean {
        val options = noAnimOptionsBundle

        val atm = atmService
        val atmMethod = atmMoveTaskMethod
        if (atm != null && atmMethod != null && invokeCachedMoveTask(atm, atmMethod, taskId, options)) {
            return true
        }

        val am = amService
        val amMethod = amMoveTaskMethod
        if (am != null && amMethod != null && invokeCachedMoveTask(am, amMethod, taskId, options)) {
            return true
        }

        return false
    }

    private fun invokeCachedMoveTask(
        service: Any,
        method: Method,
        taskId: Int,
        options: Bundle
    ): Boolean {
        return try {
            when (method.parameterTypes.size) {
                5 -> {
                    method.invoke(
                        service,
                        null,
                        "com.android.shell",
                        taskId,
                        ActivityManager.MOVE_TASK_NO_USER_ACTION,
                        options
                    )
                    true
                }

                3 -> {
                    method.invoke(service, taskId, ActivityManager.MOVE_TASK_NO_USER_ACTION, options)
                    true
                }

                else -> false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "moveTaskToFront(taskId=$taskId) threw: ${t.cause?.message ?: t.message}")
            false
        }
    }

    private fun startActivityFromRecentsViaBinder(taskId: Int): Boolean {
        val atm = atmService ?: return false
        val method = atmStartFromRecentsMethod ?: return false
        return try {
            val rc = method.invoke(atm, taskId, noAnimOptionsBundle) as? Int
            rc == null || rc >= 0
        } catch (t: Throwable) {
            Log.w(TAG, "startActivityFromRecents(taskId=$taskId) threw: ${t.cause?.message ?: t.message}")
            false
        }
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
    // Zero-Animation Window/Transition Scale Management (Direct IWindowManager)
    // -------------------------------------------------------------------------

    private fun beginZeroAnimWindow(restoreDelayMs: Int) {
        synchronized(animLock) {
            restoreFuture?.cancel(false)
            restoreFuture = null

            if (!animZeroedByUs) {
                // Fast path (~0.5ms): direct IWindowManager Binder IPC
                val scales = readAnimationScalesViaWm()
                if (scales != null && scales.size >= 2) {
                    val winZero = scales[0] == 0f
                    val transZero = scales[1] == 0f
                    if (winZero && transZero) {
                        savedScales = null
                        animZeroedByUs = false
                        animZeroedViaWm = false
                        return
                    }
                    savedScales = scales.copyOf()
                    val zeroed = scales.copyOf()
                    zeroed[0] = 0f // window_animation_scale
                    zeroed[1] = 0f // transition_animation_scale
                    if (writeAnimationScalesViaWm(zeroed)) {
                        animZeroedByUs = true
                        animZeroedViaWm = true
                    }
                } else {
                    // Fallback: Settings.Global (only if IWindowManager unavailable)
                    val origWin = readGlobalSetting(KEY_WINDOW_ANIM)
                    val origTrans = readGlobalSetting(KEY_TRANSITION_ANIM)
                    val winIsZero = isZeroScale(origWin)
                    val transIsZero = isZeroScale(origTrans)
                    if (winIsZero && transIsZero) {
                        savedWindowScaleStr = null
                        savedTransitionScaleStr = null
                        animZeroedByUs = false
                        animZeroedViaWm = false
                        return
                    }
                    savedWindowScaleStr = if (winIsZero) null else (origWin ?: "1.0")
                    savedTransitionScaleStr = if (transIsZero) null else (origTrans ?: "1.0")
                    savedWindowScaleStr?.let { writeGlobalSetting(KEY_WINDOW_ANIM, "0") }
                    savedTransitionScaleStr?.let { writeGlobalSetting(KEY_TRANSITION_ANIM, "0") }
                    animZeroedByUs = true
                    animZeroedViaWm = false
                }
            }

            if (animZeroedByUs) {
                restoreFuture = restoreExecutor.schedule(
                    { restoreAnimationsImmediately() },
                    restoreDelayMs.toLong(),
                    TimeUnit.MILLISECONDS
                )
            }
        }
    }

    private fun restoreAnimationsImmediately() {
        synchronized(animLock) {
            restoreFuture?.cancel(false)
            restoreFuture = null
            if (!animZeroedByUs) return

            if (animZeroedViaWm) {
                savedScales?.let { writeAnimationScalesViaWm(it) }
                savedScales = null
            } else {
                savedWindowScaleStr?.let { writeGlobalSetting(KEY_WINDOW_ANIM, it) }
                savedTransitionScaleStr?.let { writeGlobalSetting(KEY_TRANSITION_ANIM, it) }
                savedWindowScaleStr = null
                savedTransitionScaleStr = null
            }
            animZeroedByUs = false
            animZeroedViaWm = false
        }
    }

    private fun readAnimationScalesViaWm(): FloatArray? {
        val wm = wmService ?: return null
        val method = wmGetAnimScalesMethod ?: return null
        return try {
            method.invoke(wm) as? FloatArray
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeAnimationScalesViaWm(scales: FloatArray): Boolean {
        val wm = wmService ?: return false
        val method = wmSetAnimScalesMethod ?: return false
        return try {
            method.invoke(wm, scales)
            true
        } catch (_: Throwable) {
            false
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
