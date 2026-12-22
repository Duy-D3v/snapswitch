package com.snapswitch.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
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
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Core AccessibilityService handling:
 * - Zero-lag hardware keyboard Alt+Tab interception (Key Mapper compatible)
 * - Pre-inflated paged glassmorphic HUD overlay (up to 40 apps)
 * - Dedicated high-priority switchExecutor (< 50ms switching isolated from screenshots/dumpsys)
 * - 3-tier thumbnail pipeline: Shizuku TaskSnapshot + hardened takeScreenshot + gradient placeholder
 * - Shizuku UserService fast app switching with non-Shizuku MRU fallback
 * - Built-in verification hooks (`com.snapswitch.ACTION_VERIFY_OVERLAY`)
 */
class SnapSwitchAccessibilityService : AccessibilityService() {

    private lateinit var prefs: SnapSwitchPrefs
    private lateinit var metadataCache: AppMetadataCache
    private lateinit var hudController: HudOverlayController

    private val thumbnailCache = ThumbnailCache(ThumbnailCache.MAX_ENTRIES)
    private val fallbackTracker = FallbackTaskTracker(maxCapacity = 40)
    private val stateMachine = CycleStateMachine()

    private val mainHandler = Handler(Looper.getMainLooper())

    // Dedicated MAX_PRIORITY thread exclusively for sub-50ms switching + zero-anim IPC
    private val switchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SnapSwitch-Switch").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
        }
    }

    // Isolated thread for recents list warmups & refreshes (never blocks switching)
    private val recentsExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SnapSwitch-Recents").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY
        }
    }

    // Dedicated thread for Tier-1 Shizuku TaskSnapshot IPC & JPEG decoding
    private val snapshotExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SnapSwitch-Snap").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    // Low-priority thread for Tier-2 AccessibilityService screenshot decoding & RGB_565 downscaling
    private val screenshotExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SnapSwitch-Thumb").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    private val isCapturingScreenshot = AtomicBoolean(false)
    private val hudSessionId = AtomicLong(0L)

    @Volatile
    private var activeTasks: List<RecentTaskInfo> = emptyList()

    @Volatile
    private var warmRecentsCache: List<RecentTaskInfo> = emptyList()

    @Volatile
    var hasKeyFilterCapability: Boolean = false
        private set

    @Volatile
    var lastKeySummary: String = "Press Alt+Tab to test"
        private set

    @Volatile
    var lastPerfSummary: String = "Switch: -- • Recents: 0"
        private set

    @Volatile
    private var keyDebugListener: ((String) -> Unit)? = null

    private var pendingCapturePackage: String? = null
    private var pendingRetryPackage: String? = null
    private var capturePending: Boolean = false
    private var receiverRegistered: Boolean = false
    private var shizukuListenersRegistered: Boolean = false

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        ShizukuBridge.onBinderReceived()
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        ShizukuBridge.onBinderDead()
    }

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        ShizukuBridge.onPermissionResult(requestCode, grantResult)
    }

    private val shizukuConnectListener: (ShizukuBridge.Status) -> Unit = { status ->
        if (status == ShizukuBridge.Status.CONNECTED) {
            scheduleRecentsWarmup(0L)
        }
    }

    private val captureRunnable = Runnable {
        capturePending = false
        val pkg = pendingCapturePackage ?: return@Runnable
        captureThumbnailForPackage(pkg, retryCount = 0)
    }

    private val captureRetryRunnable = Runnable {
        val pkg = pendingRetryPackage ?: return@Runnable
        pendingRetryPackage = null
        captureThumbnailForPackage(pkg, retryCount = 1)
    }

    private val refreshRecentsRunnable = Runnable {
        recentsExecutor.execute {
            val fresh = fetchRecentsBlocking(prefs.maxApps)
            if (fresh.isNotEmpty()) {
                warmRecentsCache = fresh
                updatePerfTelemetry(switchMs = null, mode = null, recentsCount = fresh.size)
                if (prefs.thumbnailsEnabled &&
                    !hudController.isVisible() &&
                    ShizukuBridge.getStatus() == ShizukuBridge.Status.CONNECTED
                ) {
                    // Event-driven warmup for top missing background tasks (not a polling loop)
                    fetchSnapshotsForTasksAsync(
                        tasks = fresh.take(WARMUP_SNAPSHOT_COUNT),
                        sessionId = hudSessionId.get(),
                        priorityIndex = 0,
                        requireVisibleHud = false,
                        logHitRate = false
                    )
                }
            }
        }
    }

    private val verifyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null || !::hudController.isInitialized || !::prefs.isInitialized) return
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    stateMachine.resetAll()
                    cancelPendingCaptures()
                    hudSessionId.incrementAndGet()
                    hudController.hide()
                    if (prefs.zeroAnimSwitch) {
                        switchExecutor.execute { ShizukuBridge.cancelZeroAnim() }
                    }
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
        listener?.invoke("$lastPerfSummary\nKey: $lastKeySummary")
    }

    fun ensureShizukuBound() {
        ShizukuBridge.ensureBoundIfPermitted()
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
            when (key) {
                SnapSwitchPrefs.KEY_THUMBNAILS -> {
                    if (!prefs.thumbnailsEnabled) {
                        cancelPendingCaptures()
                        thumbnailCache.evictAll()
                    }
                }

                SnapSwitchPrefs.KEY_MAX_APPS -> scheduleRecentsWarmup(0L)
                SnapSwitchPrefs.KEY_KEEP_ALIVE -> syncKeepAliveService()
            }
        }

        metadataCache = AppMetadataCache(this, maxEntries = 48)
        hudController = HudOverlayController(
            context = this,
            metadataCache = metadataCache,
            thumbnailCache = thumbnailCache,
            onCardClicked = { index -> handleCardClick(index) },
            onOutsideTapped = { handleOutsideTap() }
        ).also {
            it.onPageNavigated = { targetIndex -> handlePageNavigated(targetIndex) }
        }
        hudController.attach()

        registerShizukuListeners()
        ShizukuBridge.addStatusListener(shizukuConnectListener)
        ShizukuBridge.setDaemonActive(true)
        syncKeepAliveService()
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
                "keyFilterCap=$hasKeyFilterCapability, maxApps=${prefs.maxApps}, keepAlivePref=${prefs.keepAliveEnabled})"
        )
    }

    private fun registerShizukuListeners() {
        if (shizukuListenersRegistered) return
        try {
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
            shizukuListenersRegistered = true
        } catch (t: Throwable) {
            Log.w(VERIFY_TAG, "Failed registering Shizuku listeners: ${t.message}")
        }
    }

    private fun unregisterShizukuListeners() {
        if (!shizukuListenersRegistered) return
        try {
            Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        } catch (_: Throwable) {
        }
        shizukuListenersRegistered = false
    }

    private fun syncKeepAliveService() {
        if (!::prefs.isInitialized) return
        if (prefs.keepAliveEnabled) {
            KeepAliveService.start(this)
        } else {
            KeepAliveService.stop(this)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!::hudController.isInitialized || !::prefs.isInitialized) return
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        val cls = event.className?.toString()

        // Ignore own overlay/app, launchers, SystemUI, IME, and HyperOS floating bars WITHOUT cancelling pending capture
        if (pkg == packageName || hudController.isVisible()) return
        if (pkg in RecentsParser.DEFAULT_EXCLUDED_PACKAGES) return
        if (isLikelySystemOverlay(pkg, cls)) return

        fallbackTracker.recordForeground(pkg, cls)
        scheduleRecentsWarmup(RECENTS_WARMUP_DEBOUNCE_MS)

        if (prefs.thumbnailsEnabled) {
            if (pkg != pendingCapturePackage || !capturePending) {
                pendingCapturePackage = pkg
                pendingRetryPackage = null
                capturePending = true
                mainHandler.removeCallbacks(captureRunnable)
                mainHandler.removeCallbacks(captureRetryRunnable)
                mainHandler.postDelayed(captureRunnable, SCREENSHOT_DEBOUNCE_MS)
            }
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
            debugListener.invoke("$lastPerfSummary\nKey: $summary")
        }

        when (val act = result.action) {
            CycleStateMachine.Action.None -> Unit

            is CycleStateMachine.Action.OpenHud -> {
                cancelPendingCaptures()
                val sessionId = hudSessionId.incrementAndGet()
                // Pre-zero animation scales via oneway Binder IPC while HUD is open (0ms cost on Alt release)
                if (prefs.zeroAnimSwitch) {
                    switchExecutor.execute { ShizukuBridge.prepareZeroAnim(8000) }
                }
                hudController.show(activeTasks, act.initialIndex, prefs.thumbnailsEnabled)
                refreshOpenHudAsync(sessionId)
                if (prefs.thumbnailsEnabled) {
                    fetchSnapshotsForTasksAsync(
                        tasks = activeTasks,
                        sessionId = sessionId,
                        priorityIndex = act.initialIndex.coerceAtLeast(0),
                        requireVisibleHud = true,
                        logHitRate = false
                    )
                }
            }

            is CycleStateMachine.Action.UpdateSelection -> {
                hudController.updateSelection(act.selectedIndex)
            }

            is CycleStateMachine.Action.CommitSelection -> {
                hudSessionId.incrementAndGet()
                val task = activeTasks.getOrNull(act.selectedIndex)
                if (task != null) {
                    // Dispatch switch on MAX_PRIORITY executor FIRST so Binder IPC runs in parallel with HUD hide
                    performSwitchAsync(task)
                }
                hudController.hide()
            }

            CycleStateMachine.Action.CancelHud -> {
                hudSessionId.incrementAndGet()
                hudController.hide()
                if (prefs.zeroAnimSwitch) {
                    switchExecutor.execute { ShizukuBridge.cancelZeroAnim() }
                }
            }
        }

        return result.consumed
    }

    override fun onInterrupt() {
        stateMachine.resetAll()
        hudSessionId.incrementAndGet()
        if (::hudController.isInitialized) {
            hudController.hide()
        }
        if (::prefs.isInitialized && prefs.zeroAnimSwitch) {
            switchExecutor.execute { ShizukuBridge.cancelZeroAnim() }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Safe no-op: closing MainActivity or clearing Recents must NEVER stop this daemon,
        // tear down HudOverlayController, or unbind Shizuku SwitcherUserService.
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            val targetThumbSize = if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                (thumbnailCache.maxEntries / 4).coerceAtLeast(4)
            } else {
                (thumbnailCache.maxEntries / 2).coerceAtLeast(6)
            }
            val before = thumbnailCache.size()
            thumbnailCache.trimToSize(targetThumbSize)
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL && ::metadataCache.isInitialized) {
                metadataCache.trimToSize(16)
            }
            Log.i(
                VERIFY_TAG,
                "onTrimMemory(level=$level) trimmed thumbs $before->${thumbnailCache.size()} " +
                    "bytes=${thumbnailCache.approximateByteCount()}"
            )
        }
    }

    override fun onDestroy() {
        unregisterShizukuListeners()
        ShizukuBridge.removeStatusListener(shizukuConnectListener)
        ShizukuBridge.setDaemonActive(false)
        ShizukuBridge.unbind()
        KeepAliveService.stop(this)
        keyDebugListener = null
        if (receiverRegistered) {
            try {
                unregisterReceiver(verifyReceiver)
            } catch (_: Throwable) {
            }
            receiverRegistered = false
        }
        cancelPendingCaptures()
        mainHandler.removeCallbacksAndMessages(null)
        if (::prefs.isInitialized) {
            prefs.unregisterListener()
        }
        if (::hudController.isInitialized) {
            hudController.detach()
        }
        thumbnailCache.evictAll()
        switchExecutor.shutdownNow()
        recentsExecutor.shutdownNow()
        snapshotExecutor.shutdownNow()
        screenshotExecutor.shutdownNow()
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
                hudSessionId.incrementAndGet()
                mainHandler.post { hudController.hide() }
                Log.i(VERIFY_TAG, "verify=dismiss hud_hidden=true")
            }

            else -> logDiagnosticStatus()
        }
    }

    fun triggerPreviewOverlay() {
        recentsExecutor.execute {
            val t0 = SystemClock.elapsedRealtime()
            val tasks = fetchRecentsBlocking(prefs.maxApps).ifEmpty {
                buildSamplePreviewTasks()
            }
            val elapsed = SystemClock.elapsedRealtime() - t0
            warmRecentsCache = tasks
            activeTasks = tasks
            updatePerfTelemetry(switchMs = null, mode = null, recentsCount = tasks.size)
            val initial = if (tasks.size >= 2) 1 else if (tasks.isNotEmpty()) 0 else -1
            val sessionId = hudSessionId.incrementAndGet()

            mainHandler.post {
                hudController.show(tasks, initial, prefs.thumbnailsEnabled)
                Log.i(
                    VERIFY_TAG,
                    "verify=preview count=${tasks.size} elapsedMs=$elapsed shizuku=${ShizukuBridge.getStatus()} " +
                        "pagination=[${hudController.getPaginationSummary()}] " +
                        "initialThumbs=[${formatThumbBreakdown(tasks)}] " +
                        "tasks=${tasks.joinToString { "${it.packageName}#${it.taskId}" }}"
                )
            }

            if (prefs.thumbnailsEnabled) {
                fetchSnapshotsForTasksAsync(
                    tasks = tasks,
                    sessionId = sessionId,
                    priorityIndex = initial.coerceAtLeast(0),
                    requireVisibleHud = false,
                    logHitRate = true
                )
            }
        }
    }

    fun triggerVerifyRecents() {
        recentsExecutor.execute {
            val t0 = SystemClock.elapsedRealtime()
            val shizukuTasks = ShizukuBridge.getRecentTasks(prefs.maxApps)
            val tasks = fetchRecentsBlocking(prefs.maxApps)
            val elapsed = SystemClock.elapsedRealtime() - t0
            val source = if (shizukuTasks != null) "shizuku" else "fallback_mru"

            Log.i(
                VERIFY_TAG,
                "verify=recents source=$source count=${tasks.size} elapsedMs=$elapsed " +
                    "thumbs=[${formatThumbBreakdown(tasks)}] " +
                    "diag=[${ShizukuBridge.getDiagnostics()}]"
            )
            tasks.forEachIndexed { idx, task ->
                val thumbSrc = thumbnailCache.getSource(task.taskId, task.packageName)?.name ?: "FALLBACK"
                Log.i(
                    VERIFY_TAG,
                    "  recent[$idx] taskId=${task.taskId} pkg=${task.packageName} " +
                        "thumb=$thumbSrc cmp=${task.componentName}"
                )
            }
        }
    }

    fun logDiagnosticStatus() {
        val winAnim = Settings.Global.getString(contentResolver, Settings.Global.WINDOW_ANIMATION_SCALE)
        val transAnim = Settings.Global.getString(contentResolver, Settings.Global.TRANSITION_ANIMATION_SCALE)
        val tasksSnapshot = warmRecentsCache
        mainHandler.post {
            Log.i(
                VERIFY_TAG,
                "verify=status a11y=connected keyFilterCap=$hasKeyFilterCapability shizuku=${ShizukuBridge.getStatus()} " +
                    "keepAlive=${KeepAliveService.isRunning} keepAlivePref=${prefs.keepAliveEnabled} " +
                    "trigger=${prefs.triggerKey.label} zeroAnim=${prefs.zeroAnimSwitch} " +
                    "restoreMs=${prefs.restoreDelayMs} thumbsEnabled=${prefs.thumbnailsEnabled} " +
                    "thumbCount=${thumbnailCache.size()} thumbBytes=${thumbnailCache.approximateByteCount()} " +
                    "thumbBreakdown=[${formatThumbBreakdown(tasksSnapshot)}] " +
                    "pagination=[${hudController.getPaginationSummary()}] " +
                    "maxApps=${prefs.maxApps} winAnim=$winAnim transAnim=$transAnim " +
                    "diag=[${ShizukuBridge.getDiagnostics()}]"
            )
        }
    }

    // -------------------------------------------------------------------------
    // Internal Switching, Recents & 3-Tier Thumbnail Logic
    // -------------------------------------------------------------------------

    private fun handlePageNavigated(targetIndex: Int) {
        if (!hudController.isVisible()) return
        stateMachine.setSelectedIndex(targetIndex)
        hudController.updateSelection(targetIndex)
    }

    private fun handleCardClick(index: Int) {
        hudSessionId.incrementAndGet()
        val action = stateMachine.onCardClicked(index)
        if (action is CycleStateMachine.Action.CommitSelection) {
            val task = activeTasks.getOrNull(action.selectedIndex)
            if (task != null) {
                performSwitchAsync(task)
            }
        }
        hudController.hide()
    }

    private fun handleOutsideTap() {
        hudSessionId.incrementAndGet()
        stateMachine.onExternalDismiss()
        hudController.hide()
        if (prefs.zeroAnimSwitch) {
            switchExecutor.execute { ShizukuBridge.cancelZeroAnim() }
        }
    }

    private fun getInstantRecentSnapshot(): List<RecentTaskInfo> {
        val max = prefs.maxApps
        val warm = warmRecentsCache
        val fallback = fallbackTracker.getRecentTasks(max)
        if (warm.isEmpty()) return fallback
        if (fallback.isEmpty()) return reorderWithCurrentForeground(warm, max)
        return reorderWithCurrentForeground(mergeUnique(warm, fallback, max), max)
    }

    private fun refreshOpenHudAsync(sessionId: Long) {
        recentsExecutor.execute {
            val fresh = fetchRecentsBlocking(prefs.maxApps)
            if (fresh.isEmpty()) return@execute
            warmRecentsCache = fresh
            updatePerfTelemetry(switchMs = null, mode = null, recentsCount = fresh.size)
            mainHandler.post {
                if (!hudController.isVisible() || hudSessionId.get() != sessionId) return@post
                if (fresh != activeTasks) {
                    activeTasks = fresh
                    stateMachine.updateItemCount(fresh.size)
                    hudController.show(fresh, stateMachine.selectedIndex, prefs.thumbnailsEnabled)
                    if (prefs.thumbnailsEnabled) {
                        fetchSnapshotsForTasksAsync(
                            tasks = fresh,
                            sessionId = sessionId,
                            priorityIndex = stateMachine.selectedIndex.coerceAtLeast(0),
                            requireVisibleHud = true,
                            logHitRate = false
                        )
                    }
                }
            }
        }
    }

    private fun fetchRecentsBlocking(maxCount: Int): List<RecentTaskInfo> {
        val shizukuTasks = ShizukuBridge.getRecentTasks(maxCount)
        val fallbackTasks = fallbackTracker.getRecentTasks(maxCount)
        val combined = when {
            !shizukuTasks.isNullOrEmpty() && fallbackTasks.isNotEmpty() ->
                mergeUnique(shizukuTasks, fallbackTasks, maxCount)
            !shizukuTasks.isNullOrEmpty() -> shizukuTasks
            else -> fallbackTasks
        }
        return reorderWithCurrentForeground(combined, maxCount)
    }

    private fun mergeUnique(
        primary: List<RecentTaskInfo>,
        secondary: List<RecentTaskInfo>,
        maxCount: Int
    ): List<RecentTaskInfo> {
        val out = ArrayList<RecentTaskInfo>(maxCount)
        val seen = HashSet<String>(maxCount * 2)
        for (task in primary) {
            if (out.size >= maxCount) break
            if (seen.add(task.packageName)) out.add(task)
        }
        for (task in secondary) {
            if (out.size >= maxCount) break
            if (seen.add(task.packageName)) out.add(task)
        }
        return out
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
        val tDispatch = SystemClock.elapsedRealtime()
        switchExecutor.execute {
            val switchedViaShizuku = ShizukuBridge.switchToApp(
                taskId = task.taskId,
                componentName = task.componentName,
                packageName = task.packageName,
                zeroAnim = prefs.zeroAnimSwitch,
                restoreDelayMs = prefs.restoreDelayMs
            )

            val mode = if (switchedViaShizuku) {
                "shizuku"
            } else {
                fallbackSwitchToApp(task.packageName)
                "fallback"
            }

            val elapsedMs = SystemClock.elapsedRealtime() - tDispatch
            updatePerfTelemetry(switchMs = elapsedMs, mode = mode, recentsCount = warmRecentsCache.size)
        }
    }

    private fun updatePerfTelemetry(switchMs: Long?, mode: String?, recentsCount: Int) {
        val current = lastPerfSummary
        val switchPart = if (switchMs != null && mode != null) {
            "Switch: ${switchMs}ms ($mode)"
        } else {
            current.substringBefore(" •", "Switch: --")
        }
        val summary = "$switchPart • Recents: $recentsCount"
        lastPerfSummary = summary
        keyDebugListener?.invoke("$summary\nKey: $lastKeySummary")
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

    private fun cancelPendingCaptures() {
        capturePending = false
        pendingRetryPackage = null
        mainHandler.removeCallbacks(captureRunnable)
        mainHandler.removeCallbacks(captureRetryRunnable)
    }

    private fun fetchSnapshotsForTasksAsync(
        tasks: List<RecentTaskInfo>,
        sessionId: Long,
        priorityIndex: Int,
        requireVisibleHud: Boolean,
        logHitRate: Boolean
    ) {
        if (tasks.isEmpty() || !prefs.thumbnailsEnabled) return
        if (ShizukuBridge.getStatus() != ShizukuBridge.Status.CONNECTED) {
            if (logHitRate) {
                Log.i(
                    VERIFY_TAG,
                    "verify=thumbnails skipped=shizuku_not_connected " +
                        "thumbs=[${formatThumbBreakdown(tasks)}] diag=[${ShizukuBridge.getDiagnostics()}]"
                )
            }
            return
        }

        snapshotExecutor.execute {
            val t0 = SystemClock.elapsedRealtime()
            val ordered = buildPriorityOrder(tasks, priorityIndex)
            var fetched = 0
            for (task in ordered) {
                if (!prefs.thumbnailsEnabled) break
                if (requireVisibleHud && hudSessionId.get() != sessionId) break
                if (task.taskId <= 0) continue
                if (thumbnailCache.isFresh(task.packageName, SNAPSHOT_FRESHNESS_MS)) continue

                val bytes = ShizukuBridge.getTaskThumbnail(
                    taskId = task.taskId,
                    maxWidth = ThumbnailCache.MAX_WIDTH,
                    maxHeight = ThumbnailCache.MAX_HEIGHT
                ) ?: continue
                if (bytes.isEmpty()) continue

                val bmp = ThumbnailCache.decodeCompressedBytes(bytes) ?: continue
                thumbnailCache.put(
                    taskId = task.taskId,
                    packageName = task.packageName,
                    bitmap = bmp,
                    source = ThumbnailCache.ThumbSource.SNAPSHOT
                )
                fetched++

                mainHandler.post {
                    if (hudController.isVisible() && hudSessionId.get() == sessionId) {
                        hudController.updateCardThumbnail(
                            packageName = task.packageName,
                            bitmap = bmp,
                            animateCrossfade = true
                        )
                    }
                }
            }

            if (logHitRate) {
                val elapsed = SystemClock.elapsedRealtime() - t0
                mainHandler.post {
                    Log.i(
                        VERIFY_TAG,
                        "verify=thumbnails fetched=$fetched elapsedMs=$elapsed " +
                            "thumbs=[${formatThumbBreakdown(tasks)}] " +
                            "pagination=[${hudController.getPaginationSummary()}] " +
                            "diag=[${ShizukuBridge.getDiagnostics()}]"
                    )
                }
            }
        }
    }

    private fun buildPriorityOrder(tasks: List<RecentTaskInfo>, priorityIndex: Int): List<RecentTaskInfo> {
        if (tasks.size <= 1) return tasks
        val center = priorityIndex.coerceIn(0, tasks.lastIndex)
        val ordered = ArrayList<RecentTaskInfo>(tasks.size)
        ordered.add(tasks[center])
        var offset = 1
        while (ordered.size < tasks.size) {
            val right = center + offset
            if (right < tasks.size) ordered.add(tasks[right])
            val left = center - offset
            if (left >= 0) ordered.add(tasks[left])
            offset++
        }
        return ordered
    }

    private fun formatThumbBreakdown(tasks: List<RecentTaskInfo>): String {
        if (tasks.isEmpty()) return "snapshot=0 screenshot=0 fallback=0 total=0"
        var snapCount = 0
        var shotCount = 0
        var fallbackCount = 0
        for (task in tasks) {
            val bmp = thumbnailCache.get(task.taskId, task.packageName)
            if (bmp == null) {
                fallbackCount++
                continue
            }
            when (thumbnailCache.getSource(task.taskId, task.packageName)) {
                ThumbnailCache.ThumbSource.SNAPSHOT -> snapCount++
                ThumbnailCache.ThumbSource.SCREENSHOT -> shotCount++
                null -> shotCount++
            }
        }
        val hits = snapCount + shotCount
        return "hits=$hits/${tasks.size} snapshot=$snapCount screenshot=$shotCount fallback=$fallbackCount"
    }

    private fun captureThumbnailForPackage(targetPkg: String, retryCount: Int) {
        if (!prefs.thumbnailsEnabled || hudController.isVisible()) return
        if (fallbackTracker.currentForegroundPackage != targetPkg) return
        if (!isCapturingScreenshot.compareAndSet(false, true)) return

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val bmp = ThumbnailCache.decodeAndDownscale(
                                screenshot.hardwareBuffer,
                                screenshot.colorSpace
                            )
                            if (bmp != null) {
                                val taskId = warmRecentsCache.firstOrNull {
                                    it.packageName == targetPkg
                                }?.taskId ?: -1
                                thumbnailCache.put(
                                    taskId = taskId,
                                    packageName = targetPkg,
                                    bitmap = bmp,
                                    source = ThumbnailCache.ThumbSource.SCREENSHOT
                                )
                            }
                        } finally {
                            isCapturingScreenshot.set(false)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        isCapturingScreenshot.set(false)
                        if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT &&
                            retryCount == 0 &&
                            prefs.thumbnailsEnabled &&
                            fallbackTracker.currentForegroundPackage == targetPkg
                        ) {
                            pendingRetryPackage = targetPkg
                            mainHandler.removeCallbacks(captureRetryRunnable)
                            mainHandler.postDelayed(captureRetryRunnable, SCREENSHOT_RETRY_DELAY_MS)
                        }
                    }
                }
            )
        } catch (_: Throwable) {
            isCapturingScreenshot.set(false)
        }
    }

    private fun isLikelySystemOverlay(pkg: String, cls: String?): Boolean {
        val lowerPkg = pkg.lowercase()
        if (lowerPkg.contains("inputmethod") ||
            lowerPkg.contains("gboard") ||
            lowerPkg == "com.miui.freeform" ||
            lowerPkg == "com.xiaomi.mirror" ||
            lowerPkg == "com.miui.notification" ||
            lowerPkg == "com.miui.systemui"
        ) {
            return true
        }
        if (cls != null && (
                cls.contains("Toast") ||
                    cls.contains("VolumeDialog") ||
                    cls.contains("InputMethod") ||
                    cls.contains("PopupWindow")
                )
        ) {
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

        private const val SCREENSHOT_DEBOUNCE_MS = 450L
        private const val SCREENSHOT_RETRY_DELAY_MS = 1100L
        private const val RECENTS_WARMUP_DEBOUNCE_MS = 100L
        private const val SNAPSHOT_FRESHNESS_MS = 1500L
        private const val WARMUP_SNAPSHOT_COUNT = 6

        @Volatile
        var instance: SnapSwitchAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null
    }
}
