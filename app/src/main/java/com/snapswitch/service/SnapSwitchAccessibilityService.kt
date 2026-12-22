package com.snapswitch.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.snapswitch.RecentTaskInfo
import com.snapswitch.core.CycleStateMachine
import com.snapswitch.core.FallbackTaskTracker
import com.snapswitch.core.RecentsParser
import com.snapswitch.core.SnapSwitchPrefs
import com.snapswitch.core.ThumbnailCache
import com.snapswitch.shizuku.ShizukuBridge
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Core AccessibilityService handling:
 * - Zero-lag hardware keyboard Alt+Tab interception (Key Mapper compatible)
 * - Pre-inflated glassmorphic HUD overlay
 * - Debounced event-driven screenshot thumbnail caching (1200ms)
 * - Shizuku UserService fast app switching with non-Shizuku MRU fallback
 * - Built-in verification hooks (`com.snapswitch.ACTION_VERIFY_OVERLAY`)
 */
class SnapSwitchAccessibilityService : AccessibilityService() {

    private lateinit var prefs: SnapSwitchPrefs
    private lateinit var metadataCache: AppMetadataCache
    private lateinit var hudController: HudOverlayController

    private val thumbnailCache = ThumbnailCache(ThumbnailCache.MAX_ENTRIES)
    private val fallbackTracker = FallbackTaskTracker()
    private val stateMachine = CycleStateMachine()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SnapSwitch-Worker").apply { isDaemon = true }
    }

    private val isCapturingScreenshot = AtomicBoolean(false)

    @Volatile
    private var activeTasks: List<RecentTaskInfo> = emptyList()

    @Volatile
    private var warmRecentsCache: List<RecentTaskInfo> = emptyList()

    @Volatile
    var hasKeyFilterCapability: Boolean = false
        private set

    @Volatile
    var lastKeySummary: String = "Press Alt+Tab (or configured trigger) to verify key delivery"
        private set

    @Volatile
    private var keyDebugListener: ((String) -> Unit)? = null

    private var pendingCapturePackage: String? = null
    private var receiverRegistered: Boolean = false

    private val shizukuConnectListener: (ShizukuBridge.Status) -> Unit = { status ->
        if (status == ShizukuBridge.Status.CONNECTED) {
            scheduleRecentsWarmup(0L)
        }
    }

    private val captureRunnable = Runnable {
        val pkg = pendingCapturePackage ?: return@Runnable
        captureThumbnailForPackage(pkg)
    }

    private val refreshRecentsRunnable = Runnable {
        bgExecutor.execute {
            val fresh = fetchRecentsBlocking(prefs.maxApps)
            if (fresh.isNotEmpty()) {
                warmRecentsCache = fresh
            }
        }
    }

    private val verifyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null || !::hudController.isInitialized || !::prefs.isInitialized) return
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    stateMachine.resetAll()
                    mainHandler.removeCallbacks(captureRunnable)
                    hudController.hide()
                }

                ACTION_VERIFY_OVERLAY -> {
                    val mode = intent.getStringExtra(EXTRA_MODE)
                        ?: intent.getStringExtra(EXTRA_VERIFY)
                        ?: "preview"
                    handleVerifyCommand(mode)
                }
            }
        }
    }

    fun setKeyDebugListener(listener: ((String) -> Unit)?) {
        keyDebugListener = listener
        listener?.invoke(lastKeySummary)
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this

        // Ensure FLAG_REQUEST_FILTER_KEY_EVENTS is active and verify capability bit
        try {
            val info = serviceInfo
            if (info != null) {
                if ((info.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) == 0) {
                    info.flags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
                    serviceInfo = info
                }
                hasKeyFilterCapability =
                    (info.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_FILTER_KEY_EVENTS) != 0
            }
        } catch (t: Throwable) {
            Log.w(VERIFY_TAG, "serviceInfo check warning: ${t.message}")
        }

        prefs = SnapSwitchPrefs(this)
        stateMachine.setTriggerKeyCode(prefs.triggerKey.keyCode)
        prefs.registerListener { key ->
            stateMachine.setTriggerKeyCode(prefs.triggerKey.keyCode)
            if (key == SnapSwitchPrefs.KEY_THUMBNAILS && !prefs.thumbnailsEnabled) {
                mainHandler.removeCallbacks(captureRunnable)
                thumbnailCache.evictAll()
            }
        }

        metadataCache = AppMetadataCache(this)
        hudController = HudOverlayController(
            context = this,
            metadataCache = metadataCache,
            thumbnailCache = thumbnailCache,
            onCardClicked = { index -> handleCardClick(index) },
            onOutsideTapped = { handleOutsideTap() }
        )
        hudController.attach()

        ShizukuBridge.initialize()
        ShizukuBridge.addStatusListener(shizukuConnectListener)
        scheduleRecentsWarmup(0L)

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(ACTION_VERIFY_OVERLAY)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(verifyReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(verifyReceiver, filter)
        }
        receiverRegistered = true

        Log.i(
            VERIFY_TAG,
            "SnapSwitchAccessibilityService connected (trigger=${prefs.triggerKey.label}, " +
                "keyFilterCap=$hasKeyFilterCapability)"
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!::hudController.isInitialized || !::prefs.isInitialized) return
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        val cls = event.className?.toString()

        // Ignore own overlay/app, launchers, SystemUI, and transient dialogs while HUD is open
        if (pkg == packageName || hudController.isVisible()) return
        if (pkg in RecentsParser.DEFAULT_EXCLUDED_PACKAGES) return
        if (isLikelySystemOverlay(pkg, cls)) return

        fallbackTracker.recordForeground(pkg, cls)
        scheduleRecentsWarmup(RECENTS_WARMUP_DEBOUNCE_MS)

        if (prefs.thumbnailsEnabled) {
            pendingCapturePackage = pkg
            mainHandler.removeCallbacks(captureRunnable)
            mainHandler.postDelayed(captureRunnable, SCREENSHOT_DEBOUNCE_MS)
        }
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null || !::hudController.isInitialized || !::prefs.isInitialized) return false

        val action = when (event.action) {
            KeyEvent.ACTION_DOWN -> CycleStateMachine.ACTION_DOWN
            KeyEvent.ACTION_UP -> CycleStateMachine.ACTION_UP
            else -> return false
        }

        val result = stateMachine.onKeyEvent(
            action = action,
            keyCode = event.keyCode,
            repeatCount = event.repeatCount,
            metaAltPressed = event.isAltPressed,
            metaShiftPressed = event.isShiftPressed,
            currentItemCountProvider = {
                val snapshot = getInstantRecentSnapshot()
                activeTasks = snapshot
                snapshot.size
            }
        )

        // Zero-cost when MainActivity is closed; updates live key monitor only when UI listener is attached
        val debugListener = keyDebugListener
        if (debugListener != null) {
            val actionName = if (action == CycleStateMachine.ACTION_DOWN) "DOWN" else "UP"
            val keyName = KeyEvent.keyCodeToString(event.keyCode).removePrefix("KEYCODE_")
            val summary = "$keyName $actionName (alt=${stateMachine.isAltHeld || event.isAltPressed}, " +
                "consumed=${result.consumed}, action=${result.action::class.simpleName})"
            lastKeySummary = summary
            debugListener.invoke(summary)
        }

        when (val act = result.action) {
            CycleStateMachine.Action.None -> Unit

            is CycleStateMachine.Action.OpenHud -> {
                mainHandler.removeCallbacks(captureRunnable)
                hudController.show(activeTasks, act.initialIndex, prefs.thumbnailsEnabled)
                refreshOpenHudAsync()
            }

            is CycleStateMachine.Action.UpdateSelection -> {
                hudController.updateSelection(act.selectedIndex)
            }

            is CycleStateMachine.Action.CommitSelection -> {
                hudController.hide()
                val task = activeTasks.getOrNull(act.selectedIndex)
                if (task != null) {
                    performSwitchAsync(task)
                }
            }

            CycleStateMachine.Action.CancelHud -> {
                hudController.hide()
            }
        }

        return result.consumed
    }

    override fun onInterrupt() {
        stateMachine.resetAll()
        if (::hudController.isInitialized) {
            hudController.hide()
        }
    }

    override fun onDestroy() {
        ShizukuBridge.removeStatusListener(shizukuConnectListener)
        keyDebugListener = null
        if (receiverRegistered) {
            try {
                unregisterReceiver(verifyReceiver)
            } catch (_: Throwable) {
            }
            receiverRegistered = false
        }
        mainHandler.removeCallbacksAndMessages(null)
        if (::prefs.isInitialized) {
            prefs.unregisterListener()
        }
        if (::hudController.isInitialized) {
            hudController.detach()
        }
        thumbnailCache.evictAll()
        bgExecutor.shutdownNow()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // Public Diagnostic / UI Preview API
    // -------------------------------------------------------------------------

    fun handleVerifyCommand(mode: String) {
        if (!::hudController.isInitialized || !::prefs.isInitialized) return
        when (mode.lowercase()) {
            "preview" -> triggerPreviewOverlay()
            "recents" -> triggerVerifyRecents()
            "dismiss" -> {
                stateMachine.onExternalDismiss()
                mainHandler.post { hudController.hide() }
                Log.i(VERIFY_TAG, "verify=dismiss hud_hidden=true")
            }

            else -> logDiagnosticStatus()
        }
    }

    fun triggerPreviewOverlay() {
        bgExecutor.execute {
            val t0 = SystemClock.elapsedRealtime()
            val tasks = fetchRecentsBlocking(prefs.maxApps).ifEmpty {
                buildSamplePreviewTasks()
            }
            val elapsed = SystemClock.elapsedRealtime() - t0
            warmRecentsCache = tasks
            activeTasks = tasks
            val initial = if (tasks.size >= 2) 1 else if (tasks.isNotEmpty()) 0 else -1

            Log.i(
                VERIFY_TAG,
                "verify=preview count=${tasks.size} elapsedMs=$elapsed shizuku=${ShizukuBridge.getStatus()} " +
                    "thumbs=${thumbnailCache.size()} tasks=${tasks.joinToString { "${it.packageName}#${it.taskId}" }}"
            )

            mainHandler.post {
                hudController.show(tasks, initial, prefs.thumbnailsEnabled)
            }
        }
    }

    fun triggerVerifyRecents() {
        bgExecutor.execute {
            val t0 = SystemClock.elapsedRealtime()
            val shizukuTasks = ShizukuBridge.getRecentTasks(prefs.maxApps)
            val tasks = shizukuTasks ?: fallbackTracker.getRecentTasks(prefs.maxApps)
            val elapsed = SystemClock.elapsedRealtime() - t0
            val source = if (shizukuTasks != null) "shizuku" else "fallback_mru"

            Log.i(
                VERIFY_TAG,
                "verify=recents source=$source count=${tasks.size} elapsedMs=$elapsed " +
                    "diag=[${ShizukuBridge.getDiagnostics()}]"
            )
            tasks.forEachIndexed { idx, task ->
                Log.i(
                    VERIFY_TAG,
                    "  recent[$idx] taskId=${task.taskId} pkg=${task.packageName} cmp=${task.componentName}"
                )
            }
        }
    }

    fun logDiagnosticStatus() {
        val winAnim = Settings.Global.getString(contentResolver, Settings.Global.WINDOW_ANIMATION_SCALE)
        val transAnim = Settings.Global.getString(contentResolver, Settings.Global.TRANSITION_ANIMATION_SCALE)
        Log.i(
            VERIFY_TAG,
            "verify=status a11y=connected shizuku=${ShizukuBridge.getStatus()} " +
                "trigger=${prefs.triggerKey.label} zeroAnim=${prefs.zeroAnimSwitch} " +
                "restoreMs=${prefs.restoreDelayMs} thumbsEnabled=${prefs.thumbnailsEnabled} " +
                "thumbCount=${thumbnailCache.size()} thumbBytes=${thumbnailCache.approximateByteCount()} " +
                "maxApps=${prefs.maxApps} winAnim=$winAnim transAnim=$transAnim " +
                "diag=[${ShizukuBridge.getDiagnostics()}]"
        )
    }

    // -------------------------------------------------------------------------
    // Internal Switching, Recents & Screenshot Logic
    // -------------------------------------------------------------------------

    private fun handleCardClick(index: Int) {
        val action = stateMachine.onCardClicked(index)
        hudController.hide()
        if (action is CycleStateMachine.Action.CommitSelection) {
            val task = activeTasks.getOrNull(action.selectedIndex)
            if (task != null) {
                performSwitchAsync(task)
            }
        }
    }

    private fun handleOutsideTap() {
        stateMachine.onExternalDismiss()
        hudController.hide()
    }

    private fun getInstantRecentSnapshot(): List<RecentTaskInfo> {
        val max = prefs.maxApps
        val warm = warmRecentsCache
        if (warm.isNotEmpty()) {
            return reorderWithCurrentForeground(warm, max)
        }
        val fallback = fallbackTracker.getRecentTasks(max)
        if (fallback.isNotEmpty()) {
            return fallback
        }
        return emptyList()
    }

    private fun refreshOpenHudAsync() {
        bgExecutor.execute {
            val fresh = fetchRecentsBlocking(prefs.maxApps)
            if (fresh.isEmpty()) return@execute
            warmRecentsCache = fresh
            mainHandler.post {
                if (!hudController.isVisible()) return@post
                if (fresh != activeTasks) {
                    activeTasks = fresh
                    stateMachine.updateItemCount(fresh.size)
                    hudController.show(fresh, stateMachine.selectedIndex, prefs.thumbnailsEnabled)
                }
            }
        }
    }

    private fun fetchRecentsBlocking(maxCount: Int): List<RecentTaskInfo> {
        val shizukuTasks = ShizukuBridge.getRecentTasks(maxCount)
        if (!shizukuTasks.isNullOrEmpty()) {
            return reorderWithCurrentForeground(shizukuTasks, maxCount)
        }
        return fallbackTracker.getRecentTasks(maxCount)
    }

    private fun reorderWithCurrentForeground(
        tasks: List<RecentTaskInfo>,
        maxCount: Int
    ): List<RecentTaskInfo> {
        val fg = fallbackTracker.currentForegroundPackage
        if (fg.isNullOrBlank() || fg in RecentsParser.DEFAULT_EXCLUDED_PACKAGES || tasks.isEmpty()) {
            return tasks.take(maxCount)
        }
        val idx = tasks.indexOfFirst { it.packageName == fg }
        if (idx <= 0) return tasks.take(maxCount)

        val reordered = ArrayList<RecentTaskInfo>(tasks.size)
        reordered.add(tasks[idx])
        for (i in tasks.indices) {
            if (i != idx) reordered.add(tasks[i])
        }
        return reordered.take(maxCount)
    }

    private fun performSwitchAsync(task: RecentTaskInfo) {
        bgExecutor.execute {
            val switchedViaShizuku = ShizukuBridge.switchToApp(
                taskId = task.taskId,
                componentName = task.componentName,
                packageName = task.packageName,
                zeroAnim = prefs.zeroAnimSwitch,
                restoreDelayMs = prefs.restoreDelayMs
            )

            if (!switchedViaShizuku) {
                fallbackSwitchToApp(task.packageName)
            }
        }
    }

    private fun fallbackSwitchToApp(packageName: String) {
        try {
            val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return
            launchIntent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
            val opts = ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle()
            startActivity(launchIntent, opts)
        } catch (t: Throwable) {
            Log.w(VERIFY_TAG, "Fallback launch failed for $packageName: ${t.message}")
        }
    }

    private fun scheduleRecentsWarmup(delayMs: Long) {
        mainHandler.removeCallbacks(refreshRecentsRunnable)
        mainHandler.postDelayed(refreshRecentsRunnable, delayMs)
    }

    private fun captureThumbnailForPackage(targetPkg: String) {
        if (!prefs.thumbnailsEnabled || hudController.isVisible()) return
        if (fallbackTracker.currentForegroundPackage != targetPkg) return
        if (!isCapturingScreenshot.compareAndSet(false, true)) return

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                bgExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val bmp = ThumbnailCache.decodeAndDownscale(
                                screenshot.hardwareBuffer,
                                screenshot.colorSpace
                            )
                            if (bmp != null) {
                                thumbnailCache.put(targetPkg, bmp)
                            }
                        } finally {
                            isCapturingScreenshot.set(false)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        isCapturingScreenshot.set(false)
                    }
                }
            )
        } catch (_: Throwable) {
            isCapturingScreenshot.set(false)
        }
    }

    private fun isLikelySystemOverlay(pkg: String, cls: String?): Boolean {
        if (pkg.contains("inputmethod", ignoreCase = true) || pkg.contains("gboard", ignoreCase = true)) {
            return true
        }
        if (cls != null && (cls.contains("Toast") || cls.contains("VolumeDialog") || cls.contains("InputMethod"))) {
            return true
        }
        return false
    }

    private fun buildSamplePreviewTasks(): List<RecentTaskInfo> {
        val installed = listOf(
            "com.android.settings",
            "com.android.chrome",
            "com.google.android.youtube",
            packageName
        )
        val available = installed.mapNotNull { pkg ->
            try {
                packageManager.getApplicationInfo(pkg, 0)
                RecentTaskInfo(taskId = -1, packageName = pkg, componentName = "")
            } catch (_: Throwable) {
                null
            }
        }
        return available.ifEmpty {
            listOf(RecentTaskInfo(taskId = -1, packageName = packageName, componentName = ""))
        }
    }

    companion object {
        const val VERIFY_TAG = "SnapSwitchVerify"
        const val ACTION_VERIFY_OVERLAY = "com.snapswitch.ACTION_VERIFY_OVERLAY"
        const val EXTRA_MODE = "mode"
        const val EXTRA_VERIFY = "verify"

        private const val SCREENSHOT_DEBOUNCE_MS = 1200L
        private const val RECENTS_WARMUP_DEBOUNCE_MS = 140L

        @Volatile
        var instance: SnapSwitchAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null
    }
}
