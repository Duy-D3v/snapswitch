package com.snapswitch.shizuku

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.annotation.Keep
import com.snapswitch.ISwitcherService
import com.snapswitch.RecentTaskInfo
import com.snapswitch.core.AccessibilityHealer
import com.snapswitch.core.RecentsParser
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running in shell UID (2000).
 *
 * Sub-50ms switching + real-time system TaskSnapshot thumbnails:
 * - Caches IActivityTaskManager, IActivityManager, IWindowManager Binder proxies and
 *   reflected Method handles ONCE at startup.
 * - Direct IWindowManager.getAnimationScales / setAnimationScales (~0.5ms).
 * - Fetches live TaskSnapshot HardwareBuffers via IActivityTaskManager.getTaskSnapshot(...)
 *   across Android 11–16 overloads, downscaled to RGB_565 JPEG (~15–30 KB).
 * - Fetches recent tasks via Binder IPC (RECENT_IGNORE_UNAVAILABLE only, NEVER RECENT_WITH_EXCLUDED)
 *   with strict exclude/type/launchable-app filtering and clean dumpsys fallback.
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

    // Cached Binder proxies & Method handles
    @Volatile private var atmService: Any? = null
    @Volatile private var atmMoveTaskMethod: Method? = null
    @Volatile private var atmStartFromRecentsMethod: Method? = null
    @Volatile private var atmGetRecentTasksMethod: Method? = null
    @Volatile private var atmRemoveTaskMethod: Method? = null
    @Volatile private var getTaskSnapshotMethods: List<Pair<Any, Method>> = emptyList()
    @Volatile private var takeTaskSnapshotMethods: List<Pair<Any, Method>> = emptyList()

    @Volatile private var amService: Any? = null
    @Volatile private var amMoveTaskMethod: Method? = null
    @Volatile private var amGetRecentTasksMethod: Method? = null
    @Volatile private var amRemoveTaskMethod: Method? = null

    @Volatile private var wmService: Any? = null
    @Volatile private var wmGetAnimScalesMethod: Method? = null
    @Volatile private var wmSetAnimScalesMethod: Method? = null

    private val noAnimOptionsBundle: Bundle by lazy { createNoAnimOptionsBundle() }

    private data class CachedThumb(
        val snapshotId: Long,
        val captureTime: Long,
        val bytes: ByteArray,
        val maxWidth: Int,
        val maxHeight: Int
    )

    private val snapshotByteCache = ConcurrentHashMap<Int, CachedThumb>()
    private val launchableCache = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private val snapshotHits = AtomicInteger(0)
    private val snapshotMisses = AtomicInteger(0)

    @Volatile private var cachedHomePackage: String? = null
    @Volatile private var cachedHomeResolvedAtMs: Long = 0L

    @Volatile private var snapshotSignatureSummary: String = "none"
    @Volatile private var lastSnapshotError: String = "none"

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
        snapshotByteCache.clear()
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
        val target = maxCount.coerceIn(1, 40)

        // Primary: Cached Binder IPC without RECENT_WITH_EXCLUDED (exact system-visible recents)
        val binderTasks = fetchRecentTasksViaBinder(target)
        if (binderTasks.isNotEmpty()) {
            lastRecentsSource = "binder"
            return binderTasks
        }

        // Fallback ONLY when Binder returned empty: strictly scoped `Visible recent tasks` parser
        val dumpsysOut = runShellCommand(arrayOf("dumpsys", "activity", "recents"))
        val excluded = buildExcludedPackages()
        val dumpsysTasks = if (!dumpsysOut.isNullOrBlank()) {
            RecentsParser.parse(dumpsysOut, target, excluded)
                .filter { isUserLaunchablePackage(it.packageName) }
        } else {
            emptyList()
        }

        lastRecentsSource = if (dumpsysTasks.isNotEmpty()) "dumpsys" else "empty"
        return dumpsysTasks
    }

    override fun getTaskThumbnail(taskId: Int, maxWidth: Int, maxHeight: Int): ByteArray? {
        if (taskId <= 0) {
            snapshotMisses.incrementAndGet()
            return null
        }

        val reqW = maxWidth.coerceIn(120, 720)
        val reqH = maxHeight.coerceIn(120, 720)

        val snapshot = fetchTaskSnapshotObject(taskId)
        if (snapshot == null) {
            snapshotMisses.incrementAndGet()
            return null
        }

        if (isSnapshotTranslucent(snapshot)) {
            closeSnapshotBufferQuietly(snapshot)
            snapshotMisses.incrementAndGet()
            return null
        }

        val snapId = invokeLongGetter(snapshot, "getId") ?: -1L
        val captureTime = invokeLongGetter(snapshot, "getCaptureTime") ?: -1L

        val cached = snapshotByteCache[taskId]
        if (cached != null &&
            snapId >= 0L &&
            captureTime >= 0L &&
            cached.snapshotId == snapId &&
            cached.captureTime == captureTime &&
            cached.maxWidth >= reqW &&
            cached.maxHeight >= reqH
        ) {
            // Release HardwareBuffer handle on the unused duplicate snapshot
            closeSnapshotBufferQuietly(snapshot)
            snapshotHits.incrementAndGet()
            return cached.bytes
        }

        val bytes = encodeSnapshotToJpeg(snapshot, reqW, reqH)
        if (bytes != null && bytes.isNotEmpty()) {
            snapshotHits.incrementAndGet()
            if (snapId >= 0L || captureTime >= 0L) {
                trimByteCacheIfNeeded()
                snapshotByteCache[taskId] = CachedThumb(
                    snapshotId = snapId,
                    captureTime = captureTime,
                    bytes = bytes,
                    maxWidth = reqW,
                    maxHeight = reqH
                )
            }
            return bytes
        }

        snapshotMisses.incrementAndGet()
        return null
    }

    override fun getTaskSnapshotBuffer(taskId: Int): HardwareBuffer? {
        if (taskId <= 0) {
            snapshotMisses.incrementAndGet()
            return null
        }
        val snapshot = fetchTaskSnapshotObject(taskId)
        if (snapshot == null) {
            snapshotMisses.incrementAndGet()
            return null
        }
        if (isSnapshotTranslucent(snapshot)) {
            closeSnapshotBufferQuietly(snapshot)
            snapshotMisses.incrementAndGet()
            return null
        }
        val hb = extractHardwareBuffer(snapshot)
        if (hb == null || hb.isClosed || hb.width <= 0 || hb.height <= 0) {
            try {
                hb?.close()
            } catch (_: Throwable) {
            }
            snapshotMisses.incrementAndGet()
            return null
        }
        snapshotHits.incrementAndGet()
        return hb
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

        // Zero animation scales via fast Binder IPC (~0.3ms) BEFORE task switch — never spawn shell here
        if (zeroAnim) {
            zeroAnimationsFastViaWm()
        }

        // Primary: cached moveTaskToFront via IActivityTaskManager / IActivityManager (~1-4ms)
        if (taskId > 0 && moveTaskToFrontViaBinder(taskId)) {
            if (zeroAnim) scheduleRestoreWindow(restoreDelayMs.coerceIn(30, 150))
            lastSwitchMethod = "binder:moveTaskToFront"
            lastSwitchMs = SystemClock.elapsedRealtime() - t0
            return true
        }

        // Secondary: cached startActivityFromRecents via IActivityTaskManager (~2-8ms)
        if (taskId > 0 && startActivityFromRecentsViaBinder(taskId)) {
            if (zeroAnim) scheduleRestoreWindow(restoreDelayMs.coerceIn(30, 150))
            lastSwitchMethod = "binder:startFromRecents"
            lastSwitchMs = SystemClock.elapsedRealtime() - t0
            return true
        }

        if (zeroAnim) {
            beginZeroAnimWindow(restoreDelayMs.coerceIn(30, 1500))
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

    override fun removeTask(taskId: Int, packageName: String?): Boolean {
        val pkg = packageName.orEmpty().trim()
        if (pkg.isNotBlank() && RecentsParser.isExcludedPackage(pkg, buildExcludedPackages())) {
            return false
        }
        if (taskId > 0) {
            snapshotByteCache.remove(taskId)
        }

        // Primary (< 3ms): cached Binder removeTask(taskId)
        if (taskId > 0) {
            val atm = atmService
            val atmMethod = atmRemoveTaskMethod
            if (atm != null && atmMethod != null && invokeRemoveTask(atm, atmMethod, taskId)) {
                return true
            }
            val am = amService
            val amMethod = amRemoveTaskMethod
            if (am != null && amMethod != null && invokeRemoveTask(am, amMethod, taskId)) {
                return true
            }
        }

        // Fallback: force-stop package (only for non-excluded user apps)
        if (pkg.isNotBlank()) {
            runShellCommand(arrayOf("am", "force-stop", pkg))
            return true
        }
        return false
    }

    override fun ensureAccessibilityAndPersistence(
        packageName: String?,
        serviceComponent: String?,
        enableOrRestart: Boolean
    ): Boolean {
        val pkg = packageName?.trim().orEmpty()
        val comp = serviceComponent?.trim().orEmpty()
        val expectedComp = AccessibilityHealer.canonicalComponentName("com.snapswitch")
        if (pkg != "com.snapswitch" || comp != expectedComp) {
            Log.w(TAG, "Rejected ensureAccessibilityAndPersistence for invalid target: $pkg/$comp")
            return false
        }

        return try {
            val grantOut = runShellCommand(
                arrayOf("pm", "grant", pkg, "android.permission.WRITE_SECURE_SETTINGS")
            )
            runShellCommand(arrayOf("cmd", "deviceidle", "whitelist", "+$pkg"))
            runShellCommand(arrayOf("cmd", "appops", "set", pkg, "RUN_IN_BACKGROUND", "allow"))
            runShellCommand(arrayOf("cmd", "appops", "set", pkg, "RUN_ANY_IN_BACKGROUND", "allow"))

            var settingsOk = true
            if (enableOrRestart) {
                val currentRaw = runShellCommand(
                    arrayOf("settings", "get", "secure", "enabled_accessibility_services")
                )?.trim()
                val withoutSelf = AccessibilityHealer.buildEnabledServicesList(
                    currentRaw,
                    pkg,
                    includeSelf = false
                )
                val withSelf = AccessibilityHealer.buildEnabledServicesList(
                    currentRaw,
                    pkg,
                    includeSelf = true
                )

                if (AccessibilityHealer.isServiceListed(currentRaw, pkg)) {
                    if (withoutSelf.isEmpty()) {
                        runShellCommand(
                            arrayOf("settings", "delete", "secure", "enabled_accessibility_services")
                        )
                    } else {
                        runShellCommand(
                            arrayOf("settings", "put", "secure", "enabled_accessibility_services", withoutSelf)
                        )
                    }
                    try {
                        Thread.sleep(150L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }

                val putServices = runShellCommand(
                    arrayOf("settings", "put", "secure", "enabled_accessibility_services", withSelf)
                )
                val putEnabled = runShellCommand(
                    arrayOf("settings", "put", "secure", "accessibility_enabled", "1")
                )
                settingsOk = putServices != null && putEnabled != null
            }

            val grantOk = grantOut != null && !grantOut.contains("Exception", ignoreCase = true)
            Log.i(
                TAG,
                "ensureAccessibilityAndPersistence(enableOrRestart=$enableOrRestart) grantOk=$grantOk settingsOk=$settingsOk"
            )
            if (enableOrRestart) settingsOk else grantOk
        } catch (t: Throwable) {
            Log.w(TAG, "ensureAccessibilityAndPersistence failed: ${t.message}")
            false
        }
    }

    override fun getDiagnostics(): String {
        val wmScales = readAnimationScalesViaWm()?.joinToString(",") { "%.1f".format(it) } ?: "n/a"
        val hits = snapshotHits.get()
        val total = hits + snapshotMisses.get()
        return "uid=${android.os.Process.myUid()} sdk=${Build.VERSION.SDK_INT} " +
            "recents=$lastRecentsSource switch=$lastSwitchMethod(${lastSwitchMs}ms) " +
            "wm=${wmService != null} scales=[$wmScales] zeroed=$animZeroedByUs " +
            "snapSig=[$snapshotSignatureSummary] snapHit=$hits/$total snapErr=$lastSnapshotError"
    }

    // -------------------------------------------------------------------------
    // One-Time Binder Proxy & Reflection Caching
    // -------------------------------------------------------------------------

    @SuppressLint("PrivateApi", "BlockedPrivateApi")
    private fun cacheSystemServices() {
        val snapGet = ArrayList<Pair<Any, Method>>()
        val snapTake = ArrayList<Pair<Any, Method>>()

        // 1. IActivityTaskManager
        val atm = resolveActivityTaskManagerService()
        if (atm != null) {
            atmService = atm
            atmMoveTaskMethod = findMoveTaskToFrontMethod(atm)
            atmStartFromRecentsMethod = findStartActivityFromRecentsMethod(atm)
            atmGetRecentTasksMethod = findGetRecentTasksMethod(atm)
            atmRemoveTaskMethod = findRemoveTaskMethod(atm)
            collectSnapshotMethods(atm, snapGet, snapTake)
        }

        // 2. IActivityManager
        val am = resolveActivityManagerService()
        if (am != null) {
            amService = am
            amMoveTaskMethod = findMoveTaskToFrontMethod(am)
            amGetRecentTasksMethod = findGetRecentTasksMethod(am)
            amRemoveTaskMethod = findRemoveTaskMethod(am)
            collectSnapshotMethods(am, snapGet, snapTake)
        }

        getTaskSnapshotMethods = snapGet
        takeTaskSnapshotMethods = snapTake
        snapshotSignatureSummary = buildSnapshotSigSummary(snapGet, snapTake)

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

    private fun collectSnapshotMethods(
        service: Any,
        getOut: MutableList<Pair<Any, Method>>,
        takeOut: MutableList<Pair<Any, Method>>
    ) {
        val methods = try {
            service.javaClass.methods
        } catch (_: Throwable) {
            return
        }
        val sortedGet = methods
            .filter { it.name == "getTaskSnapshot" }
            .sortedByDescending { it.parameterTypes.size }
        for (m in sortedGet) {
            getOut.add(service to m)
        }

        val sortedTake = methods
            .filter { it.name == "takeTaskSnapshot" }
            .sortedByDescending { it.parameterTypes.size }
        for (m in sortedTake) {
            takeOut.add(service to m)
        }
    }

    private fun buildSnapshotSigSummary(
        getList: List<Pair<Any, Method>>,
        takeList: List<Pair<Any, Method>>
    ): String {
        val parts = ArrayList<String>()
        for ((_, m) in getList) {
            parts.add("get(${m.parameterTypes.joinToString(",") { it.simpleName }})")
        }
        for ((_, m) in takeList) {
            parts.add("take(${m.parameterTypes.joinToString(",") { it.simpleName }})")
        }
        return if (parts.isEmpty()) "none" else parts.joinToString(";")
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

    private fun findRemoveTaskMethod(service: Any): Method? {
        return service.javaClass.methods.firstOrNull { m ->
            m.name == "removeTask" &&
                m.parameterTypes.size == 1 &&
                m.parameterTypes[0] == Int::class.javaPrimitiveType
        }
    }

    private fun invokeRemoveTask(service: Any, method: Method, taskId: Int): Boolean {
        return try {
            val rc = method.invoke(service, taskId)
            when (rc) {
                is Boolean -> rc
                is Int -> rc >= 0
                else -> true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "removeTask(taskId=$taskId) threw: ${t.cause?.message ?: t.message}")
            false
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
    // TaskSnapshot Reflection & Encoding (Android 11–16)
    // -------------------------------------------------------------------------

    @SuppressLint("PrivateApi", "BlockedPrivateApi")
    private fun fetchTaskSnapshotObject(taskId: Int, allowTakeFallback: Boolean = true): Any? {
        // 1. Primary: getTaskSnapshot overloads (Android 11–16)
        for ((svc, method) in getTaskSnapshotMethods) {
            val p = method.parameterTypes
            val attempts: List<Array<Any?>> = when {
                p.size == 3 &&
                    p[0] == Int::class.javaPrimitiveType &&
                    p[1] == Boolean::class.javaPrimitiveType &&
                    p[2] == Boolean::class.javaPrimitiveType -> listOf(
                    arrayOf(taskId, false, false), // cached full-res (fastest)
                    arrayOf(taskId, false, true),  // takeSnapshotIfNeeded
                    arrayOf(taskId, true, false),  // cached low-res
                    arrayOf(taskId, true, true)    // low-res + takeSnapshotIfNeeded
                )

                p.size == 2 &&
                    p[0] == Int::class.javaPrimitiveType &&
                    p[1] == Boolean::class.javaPrimitiveType -> listOf(
                    arrayOf(taskId, false), // full-res
                    arrayOf(taskId, true)   // low-res fallback
                )

                p.size == 2 &&
                    p[0] == Int::class.javaPrimitiveType &&
                    p[1] == Int::class.javaPrimitiveType -> listOf(
                    arrayOf(taskId, 0), // high-res
                    arrayOf(taskId, 1)  // low-res fallback
                )

                p.size == 1 && p[0] == Int::class.javaPrimitiveType -> listOf(
                    arrayOf(taskId)
                )

                else -> emptyList()
            }

            for (args in attempts) {
                try {
                    val snap = method.invoke(svc, *args)
                    if (snap != null) return snap
                } catch (t: Throwable) {
                    val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
                    lastSnapshotError = msg.take(80)
                }
            }
        }

        if (!allowTakeFallback) return null

        // 2. Secondary fallback: takeTaskSnapshot overloads (handles both returning & void variants)
        var invokedTakeVoid = false
        for ((svc, method) in takeTaskSnapshotMethods) {
            val p = method.parameterTypes
            val args: Array<Any?>? = when {
                p.size == 2 &&
                    p[0] == Int::class.javaPrimitiveType &&
                    p[1] == Boolean::class.javaPrimitiveType -> arrayOf(taskId, true)

                p.size == 1 && p[0] == Int::class.javaPrimitiveType -> arrayOf(taskId)
                else -> null
            }
            if (args != null) {
                try {
                    val snap = method.invoke(svc, *args)
                    if (snap != null) return snap
                    if (method.returnType == Void.TYPE || method.returnType == Void::class.java) {
                        invokedTakeVoid = true
                    }
                } catch (t: Throwable) {
                    val msg = t.cause?.message ?: t.message ?: t.javaClass.simpleName
                    lastSnapshotError = msg.take(80)
                }
            }
        }

        if (invokedTakeVoid) {
            return fetchTaskSnapshotObject(taskId, allowTakeFallback = false)
        }

        return null
    }

    @SuppressLint("PrivateApi", "BlockedPrivateApi")
    private fun extractHardwareBuffer(snapshot: Any): HardwareBuffer? {
        try {
            val method = snapshot.javaClass.getMethod("getHardwareBuffer")
            val hb = method.invoke(snapshot)
            if (hb is HardwareBuffer) return hb
        } catch (_: Throwable) {
        }
        try {
            val method = snapshot.javaClass.getMethod("getSnapshot")
            val hb = method.invoke(snapshot)
            if (hb is HardwareBuffer) return hb
        } catch (_: Throwable) {
        }
        // Fallback: inspect private field mSnapshot on TaskSnapshot across HyperOS/Android versions
        var cls: Class<*>? = snapshot.javaClass
        while (cls != null && cls != Any::class.java) {
            try {
                val field = cls.getDeclaredField("mSnapshot")
                field.isAccessible = true
                val value = field.get(snapshot)
                if (value is HardwareBuffer) return value
            } catch (_: Throwable) {
            }
            cls = cls.superclass
        }
        return null
    }

    @SuppressLint("PrivateApi", "BlockedPrivateApi")
    private fun extractColorSpace(snapshot: Any): ColorSpace? {
        return try {
            val method = snapshot.javaClass.getMethod("getColorSpace")
            method.invoke(snapshot) as? ColorSpace
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("PrivateApi", "BlockedPrivateApi")
    private fun invokeLongGetter(target: Any, name: String): Long? {
        return try {
            val m = target.javaClass.getMethod(name)
            (m.invoke(target) as? Number)?.toLong()
        } catch (_: Throwable) {
            null
        }
    }

    private fun closeSnapshotBufferQuietly(snapshot: Any) {
        try {
            extractHardwareBuffer(snapshot)?.close()
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("PrivateApi", "BlockedPrivateApi")
    private fun isSnapshotTranslucent(snapshot: Any): Boolean {
        try {
            val method = snapshot.javaClass.getMethod("isTranslucent")
            val result = method.invoke(snapshot)
            if (result is Boolean) return result
        } catch (_: Throwable) {
        }
        var cls: Class<*>? = snapshot.javaClass
        while (cls != null && cls != Any::class.java) {
            try {
                val field = cls.getDeclaredField("mIsTranslucent")
                field.isAccessible = true
                val value = field.get(snapshot)
                if (value is Boolean) return value
            } catch (_: Throwable) {
            }
            cls = cls.superclass
        }
        return false
    }

    private fun encodeSnapshotToJpeg(snapshot: Any, maxWidth: Int, maxHeight: Int): ByteArray? {
        val hb = extractHardwareBuffer(snapshot) ?: return null
        val colorSpace = extractColorSpace(snapshot)
        var hwBitmap: Bitmap? = null
        var swBitmap: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            if (hb.isClosed || hb.width <= 0 || hb.height <= 0) return null
            hwBitmap = Bitmap.wrapHardwareBuffer(hb, colorSpace)
                ?: (if (colorSpace != null) Bitmap.wrapHardwareBuffer(hb, null) else null)
                ?: Bitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB))
                ?: return null
            swBitmap = hwBitmap.copy(Bitmap.Config.RGB_565, false)
                ?: hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: return null
            scaled = downscaleToRgb565(swBitmap, maxWidth, maxHeight)
            val baos = ByteArrayOutputStream(24 * 1024)
            val ok = scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
            if (ok) baos.toByteArray() else null
        } catch (t: Throwable) {
            lastSnapshotError = (t.message ?: t.javaClass.simpleName).take(80)
            null
        } finally {
            if (scaled != null && !scaled.isRecycled) {
                scaled.recycle()
            }
            if (swBitmap != null && !swBitmap.isRecycled) {
                swBitmap.recycle()
            }
            if (hwBitmap != null && !hwBitmap.isRecycled) {
                hwBitmap.recycle()
            }
            try {
                hb.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun downscaleToRgb565(
        source: Bitmap,
        maxWidth: Int,
        maxHeight: Int
    ): Bitmap {
        val srcW = source.width.coerceAtLeast(1)
        val srcH = source.height.coerceAtLeast(1)
        val scale = min(
            min(maxWidth.toFloat() / srcW.toFloat(), maxHeight.toFloat() / srcH.toFloat()),
            1.0f
        )
        val dstW = (srcW * scale).roundToInt().coerceAtLeast(1)
        val dstH = (srcH * scale).roundToInt().coerceAtLeast(1)

        val output = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.RGB_565)
        val canvas = Canvas(output)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        canvas.drawBitmap(
            source,
            Rect(0, 0, srcW, srcH),
            Rect(0, 0, dstW, dstH),
            paint
        )
        return output
    }

    private fun trimByteCacheIfNeeded() {
        if (snapshotByteCache.size <= MAX_SNAPSHOT_BYTE_CACHE) return
        val iterator = snapshotByteCache.entries.iterator()
        var toRemove = snapshotByteCache.size - MAX_SNAPSHOT_BYTE_CACHE + 4
        while (iterator.hasNext() && toRemove > 0) {
            iterator.next()
            iterator.remove()
            toRemove--
        }
    }

    // -------------------------------------------------------------------------
    // Cached Binder: getRecentTasks (Complete List)
    // -------------------------------------------------------------------------

    private fun fetchRecentTasksViaBinder(maxCount: Int): List<RecentTaskInfo> {
        val fetchLimit = 64

        val atm = atmService
        val atmMethod = atmGetRecentTasksMethod
        if (atm != null && atmMethod != null) {
            val raw = invokeCachedGetRecentTasks(atm, atmMethod, fetchLimit)
            if (raw.isNotEmpty()) {
                return mapAndroidRecentTasks(raw, maxCount)
            }
        }

        val am = amService
        val amMethod = amGetRecentTasksMethod
        if (am != null && amMethod != null) {
            val raw = invokeCachedGetRecentTasks(am, amMethod, fetchLimit)
            if (raw.isNotEmpty()) {
                return mapAndroidRecentTasks(raw, maxCount)
            }
        }

        return emptyList()
    }

    private fun invokeCachedGetRecentTasks(service: Any, method: Method, maxNum: Int): List<*> {
        // RECENT_IGNORE_UNAVAILABLE (0x2) ONLY — never set RECENT_WITH_EXCLUDED (0x1)
        val flags = ActivityManager.RECENT_IGNORE_UNAVAILABLE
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
        val excluded = buildExcludedPackages()

        for (item in rawTasks) {
            if (out.size >= maxCount) break
            val task = item as? ActivityManager.RecentTaskInfo ?: continue

            // 1. Exclude flag check (FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS + reflective flags)
            val baseIntent: Intent? = task.baseIntent
            if (baseIntent != null) {
                if ((baseIntent.flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0) continue
                if (baseIntent.categories?.contains(Intent.CATEGORY_HOME) == true) continue
            }
            if (isTaskExcludedReflective(task)) continue

            // 2. Activity type check: allow ONLY UNDEFINED (0) or STANDARD (1)
            if (!isAllowedStandardActivityType(task)) continue

            // 3. Task validity check
            val taskId = extractTaskId(task)
            if (taskId < 0) continue
            if (taskId == 0 && task.persistentId <= 0) continue

            val canonicalCmp: ComponentName? = extractBestComponent(task)
            val pkg = canonicalCmp?.packageName
                ?: baseIntent?.`package`
                ?: continue

            if (pkg.isBlank() || !pkg.contains('.')) continue

            // 4. Explicit system utility & dynamic default HOME blocklist
            if (RecentsParser.isExcludedPackage(pkg, excluded)) continue

            // 5. Real user-launchable app gate
            if (!isUserLaunchablePackage(pkg)) continue

            // Strict package deduplication (most-recent entry wins)
            if (!seenPackages.add(pkg)) continue

            val chosenCmp = if (task.topActivity?.packageName == pkg) task.topActivity else canonicalCmp
            val cmpString = chosenCmp?.flattenToShortString().orEmpty()
            val lastActive = extractLastActiveTime(task)

            out.add(
                RecentTaskInfo(
                    taskId = if (taskId > 0) taskId else task.persistentId,
                    packageName = pkg,
                    componentName = cmpString,
                    lastActiveTime = lastActive
                )
            )
        }
        return out
    }

    private fun buildExcludedPackages(): Set<String> {
        val homePkg = resolveDefaultHomePackage()
        return if (!homePkg.isNullOrBlank()) {
            RecentsParser.DEFAULT_EXCLUDED_PACKAGES + homePkg
        } else {
            RecentsParser.DEFAULT_EXCLUDED_PACKAGES
        }
    }

    private fun resolveDefaultHomePackage(): String? {
        val now = SystemClock.elapsedRealtime()
        if (cachedHomeResolvedAtMs > 0L && (now - cachedHomeResolvedAtMs) < LAUNCHABLE_CACHE_TTL_MS) {
            return cachedHomePackage
        }
        val pm = appContext?.packageManager ?: return null
        val pkg = try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            pm.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        } catch (_: Throwable) {
            null
        }
        cachedHomePackage = pkg
        cachedHomeResolvedAtMs = now
        return pkg
    }

    @Suppress("DEPRECATION")
    private fun isUserLaunchablePackage(pkg: String): Boolean {
        val pm = appContext?.packageManager ?: return true
        val now = SystemClock.elapsedRealtime()
        launchableCache[pkg]?.let { (launchable, cachedAt) ->
            if ((now - cachedAt) < LAUNCHABLE_CACHE_TTL_MS) return launchable
        }
        val launchable = try {
            if (pm.getLaunchIntentForPackage(pkg) != null) {
                true
            } else {
                val query = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setPackage(pkg)
                pm.queryIntentActivities(query, 0).isNotEmpty()
            }
        } catch (_: Throwable) {
            false
        }
        if (launchableCache.size > 128) {
            launchableCache.clear()
        }
        launchableCache[pkg] = launchable to now
        return launchable
    }

    private fun isTaskExcludedReflective(task: ActivityManager.RecentTaskInfo): Boolean {
        for (fieldName in arrayOf("isExcluded", "excludeFromRecents")) {
            try {
                val field = task.javaClass.getField(fieldName)
                if (field.getBoolean(task)) return true
            } catch (_: Throwable) {
            }
        }
        for (methodName in arrayOf("isExcluded", "isExcludeFromRecents")) {
            try {
                val method = task.javaClass.getMethod(methodName)
                if (method.invoke(task) == true) return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    private fun isAllowedStandardActivityType(task: ActivityManager.RecentTaskInfo): Boolean {
        // Check configuration.windowConfiguration.getActivityType()
        try {
            val cfgField = task.javaClass.getField("configuration")
            val cfg = cfgField.get(task)
            if (cfg != null) {
                val winCfgField = cfg.javaClass.getField("windowConfiguration")
                val winCfg = winCfgField.get(cfg)
                if (winCfg != null) {
                    val getType = winCfg.javaClass.getMethod("getActivityType")
                    val type = (getType.invoke(winCfg) as? Int) ?: 0
                    if (type != 0 && type != 1) return false
                }
            }
        } catch (_: Throwable) {
        }
        // Check topActivityType field (UNDEFINED = 0, STANDARD = 1, HOME = 2, RECENTS = 3, ASSISTANT = 4, DREAM = 5)
        try {
            val field = task.javaClass.getField("topActivityType")
            val type = field.getInt(task)
            if (type != 0 && type != 1) return false
        } catch (_: Throwable) {
        }
        return true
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
        return readComponentField(task, "realActivity")
            ?: task.baseActivity
            ?: task.origActivity
            ?: task.baseIntent?.component
            ?: task.topActivity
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

    private fun zeroAnimationsFastViaWm() {
        synchronized(animLock) {
            restoreFuture?.cancel(false)
            restoreFuture = null
            if (animZeroedByUs) return
            val scales = readAnimationScalesViaWm() ?: return
            if (scales.size < 2) return
            if (scales[0] == 0f && scales[1] == 0f) {
                savedScales = null
                animZeroedByUs = false
                animZeroedViaWm = false
                return
            }
            savedScales = scales.copyOf()
            val zeroed = scales.copyOf()
            zeroed[0] = 0f
            zeroed[1] = 0f
            if (writeAnimationScalesViaWm(zeroed)) {
                animZeroedByUs = true
                animZeroedViaWm = true
            }
        }
    }

    private fun scheduleRestoreWindow(restoreDelayMs: Int) {
        synchronized(animLock) {
            restoreFuture?.cancel(false)
            restoreFuture = null
            if (animZeroedByUs) {
                restoreFuture = restoreExecutor.schedule(
                    { restoreAnimationsImmediately() },
                    restoreDelayMs.toLong(),
                    TimeUnit.MILLISECONDS
                )
            }
        }
    }

    private fun beginZeroAnimWindow(restoreDelayMs: Int) {
        synchronized(animLock) {
            restoreFuture?.cancel(false)
            restoreFuture = null

            if (!animZeroedByUs) {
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
                    zeroed[0] = 0f
                    zeroed[1] = 0f
                    if (writeAnimationScalesViaWm(zeroed)) {
                        animZeroedByUs = true
                        animZeroedViaWm = true
                    }
                } else {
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
        private const val JPEG_QUALITY = 82
        private const val MAX_SNAPSHOT_BYTE_CACHE = 32
        private const val LAUNCHABLE_CACHE_TTL_MS = 30_000L
    }
}
