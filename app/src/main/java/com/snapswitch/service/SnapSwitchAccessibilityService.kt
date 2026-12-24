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
import android.content.pm.PackageManager
import android.hardware.input.InputManager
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
import com.snapswitch.core.AccessibilityHealer
import com.snapswitch.core.CycleStateMachine
import com.snapswitch.core.FallbackTaskTracker
import com.snapswitch.core.HardwareKeyboardDetector
import com.snapswitch.core.HudPaginator
import com.snapswitch.core.RecentsParser
import com.snapswitch.core.SnapSwitchPrefs
import com.snapswitch.core.ThumbnailCache
import com.snapswitch.shizuku.ShizukuBridge
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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

    // Idle-timeout executors: release threads after 30s idle to save RAM/battery
    private val recentsExecutor = newIdleThreadExecutor("SnapSwitch-Recents", 1, Thread.NORM_PRIORITY)
    private val snapshotExecutor = newIdleThreadExecutor("SnapSwitch-Snap", 2, Thread.NORM_PRIORITY - 1)
    private val screenshotExecutor = newIdleThreadExecutor("SnapSwitch-Thumb", 1, Thread.MIN_PRIORITY)

    private fun newIdleThreadExecutor(name: String, maxThreads: Int, threadPriority: Int): ExecutorService {
        val threadSeq = AtomicInteger(1)
        return ThreadPoolExecutor(
            maxThreads,
            maxThreads,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue()
        ) { r ->
            val threadName = if (maxThreads == 1) name else "$name-${threadSeq.getAndIncrement()}"
            Thread(r, threadName).apply {
                isDaemon = true
                priority = threadPriority
            }
        }.apply {
            allowCoreThreadTimeOut(true)
        }
    }

    private val isCapturingScreenshot = AtomicBoolean(false)
    private val hudSessionId = AtomicLong(0L)
    private val launchableCache = ConcurrentHashMap<String, Pair<Boolean, Long>>()

    @Volatile
    private var activeTasks: List<RecentTaskInfo> = emptyList()

    @Volatile
    private var warmRecentsCache: List<RecentTaskInfo> = emptyList()

    @Volatile
    private var activeForegroundPackage: String? = null

    @Volatile
    private var lastRealForegroundPackage: String? = null

    @Volatile
    private var isNonAppWindowActive: Boolean = false

    @Volatile
    private var hasShizukuRecentsSnapshot: Boolean = false

    @Volatile
    private var cachedHomePackage: String? = null

    @Volatile
    private var cachedHomeResolvedAtMs: Long = 0L

    private var pendingHudRevealSessionId: Long = -1L

    private val revealHudRunnable = Runnable {
        val sid = pendingHudRevealSessionId
        pendingHudRevealSessionId = -1L
        if (sid > 0L &&
            stateMachine.isHudVisible &&
            hudSessionId.get() == sid &&
            !hudController.isVisible()
        ) {
            showHudNow(activeTasks, stateMachine.selectedIndex)
        }
    }

    @Volatile
    var hasKeyFilterCapability: Boolean = false
        private set

    @Volatile
    var connectedKeyboardName: String? = null
        private set

    @Volatile
    var isActiveForKeyboard: Boolean = false
        private set

    @Volatile
    private var powerStateListener: (() -> Unit)? = null

    private var inputManager: InputManager? = null
    private var inputListenerRegistered: Boolean = false
    private var lastPowerActiveState: Boolean? = null

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            updateKeyboardPowerState(reason = "device_added:$deviceId")
        }

        override fun onInputDeviceRemoved(deviceId: Int) {
            updateKeyboardPowerState(reason = "device_removed:$deviceId")
        }

        override fun onInputDeviceChanged(deviceId: Int) {
            updateKeyboardPowerState(reason = "device_changed:$deviceId")
        }
    }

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
    private var pendingRetryCount: Int = 0
    @Volatile
    private var pendingPreWarmPackage: String? = null
    private var capturePending: Boolean = false
    private val captureEpoch = AtomicLong(0L)
    @Volatile
    private var lastHudHiddenElapsedMs: Long = 0L
    private var receiverRegistered: Boolean = false
    private val persistenceHardened = AtomicBoolean(false)

    private val shizukuConnectListener: (ShizukuBridge.Status) -> Unit = { status ->
        if (status == ShizukuBridge.Status.CONNECTED) {
            if (isActiveForKeyboard) {
                scheduleRecentsWarmup(0L)
            }
            if (persistenceHardened.compareAndSet(false, true)) {
                recentsExecutor.execute {
                    try {
                        ShizukuBridge.ensureAccessibilityAndPersistence(
                            packageName = packageName,
                            serviceComponent = AccessibilityHealer.canonicalComponentName(packageName),
                            enableOrRestart = false
                        )
                    } catch (t: Throwable) {
                        persistenceHardened.set(false)
                        Log.w(VERIFY_TAG, "Background persistence hardening skipped: ${t.message}")
                    }
                }
            }
        } else {
            hasShizukuRecentsSnapshot = false
        }
    }

    private val captureRunnable = Runnable {
        capturePending = false
        val pkg = pendingCapturePackage ?: return@Runnable
        captureThumbnailForPackage(pkg, retryCount = 0)
    }

    private val captureRetryRunnable = Runnable {
        val pkg = pendingRetryPackage ?: return@Runnable
        val attempt = pendingRetryCount
        pendingRetryPackage = null
        captureThumbnailForPackage(pkg, retryCount = attempt)
    }

    private val preWarmSnapshotRunnable = Runnable {
        val pkg = pendingPreWarmPackage ?: return@Runnable
        pendingPreWarmPackage = null
        if (!isActiveForKeyboard || !prefs.thumbnailsEnabled || hudController.isVisible()) return@Runnable
        if (ShizukuBridge.getStatus() != ShizukuBridge.Status.CONNECTED) return@Runnable
        val task = warmRecentsCache.firstOrNull { it.packageName == pkg } ?: return@Runnable
        if (task.taskId <= 0) return@Runnable
        if (thumbnailCache.isFreshSnapshot(pkg, SNAPSHOT_FRESHNESS_MS)) return@Runnable
        fetchSnapshotsForTasksAsync(
            tasks = listOf(task),
            sessionId = hudSessionId.get(),
            priorityIndex = 0,
            requireVisibleHud = false,
            logHitRate = false
        )
    }

    private val refreshRecentsRunnable = Runnable {
        recentsExecutor.execute {
            try {
                val fresh = fetchRecentsBlocking(prefs.maxApps)
                warmRecentsCache = fresh
                if (fresh.isNotEmpty() || ShizukuBridge.getStatus() == ShizukuBridge.Status.CONNECTED) {
                    thumbnailCache.retainPackages(fresh.mapTo(HashSet(fresh.size * 2)) { it.packageName })
                }
                updatePerfTelemetry(switchMs = null, mode = null, recentsCount = fresh.size)
                if (fresh.isNotEmpty() &&
                    prefs.thumbnailsEnabled &&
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
            } catch (t: Throwable) {
                Log.e(VERIFY_TAG, "refreshRecentsRunnable guard caught: ${t.message}", t)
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
                    cancelPendingPreWarm()
                    cancelPendingHudReveal()
                    hudSessionId.incrementAndGet()
                    hideHudNow()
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

    fun setPowerStateListener(listener: (() -> Unit)?) {
        powerStateListener = listener
    }

    fun refreshKeyboardPowerStateNow() {
        mainHandler.post { updateKeyboardPowerState(reason = "manual_refresh") }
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

                SnapSwitchPrefs.KEY_MAX_APPS -> if (isActiveForKeyboard) scheduleRecentsWarmup(0L)
                SnapSwitchPrefs.KEY_KEEP_ALIVE -> syncKeepAliveService()
                SnapSwitchPrefs.KEY_KEYBOARD_ONLY -> updateKeyboardPowerState(reason = "pref_changed")
            }
        }

        metadataCache = AppMetadataCache(this, maxEntries = 48)
        thumbnailCache.attachDiskCache(
            dir = File(cacheDir, "thumbs_v2"),
            legacyDirToPurge = File(cacheDir, "thumbs")
        )
        hudController = HudOverlayController(
            context = this,
            metadataCache = metadataCache,
            thumbnailCache = thumbnailCache,
            onCardClicked = { index -> handleCardClick(index) },
            onOutsideTapped = { handleOutsideTap() }
        ).also {
            it.onPageNavigated = { targetIndex -> handlePageNavigated(targetIndex) }
            it.onCardHovered = { targetIndex -> handleCardHover(targetIndex) }
            it.onCardCloseClicked = { targetIndex -> handleCardClose(targetIndex) }
            it.onWheelScroll = { delta -> handleWheelScroll(delta) }
        }
        hudController.attach()

        ShizukuBridge.ensureInitialized()
        registerInputDeviceListener()
        ShizukuBridge.addStatusListener(shizukuConnectListener)
        updateKeyboardPowerState(reason = "service_connected")
        syncKeepAliveService()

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

    private fun registerInputDeviceListener() {
        if (inputListenerRegistered) return
        try {
            val im = getSystemService(Context.INPUT_SERVICE) as? InputManager ?: return
            im.registerInputDeviceListener(inputDeviceListener, mainHandler)
            inputManager = im
            inputListenerRegistered = true
        } catch (t: Throwable) {
            Log.w(VERIFY_TAG, "Failed registering InputDeviceListener: ${t.message}")
        }
    }

    private fun unregisterInputDeviceListener() {
        if (!inputListenerRegistered) return
        try {
            inputManager?.unregisterInputDeviceListener(inputDeviceListener)
        } catch (_: Throwable) {
        }
        inputListenerRegistered = false
        inputManager = null
    }

    private fun updateKeyboardPowerState(reason: String) {
        if (!::prefs.isInitialized || !::hudController.isInitialized) return
        try {
            val kbName = HardwareKeyboardDetector.findConnectedKeyboardName(this)
            connectedKeyboardName = kbName
            val shouldBeActive = !prefs.keyboardOnlyMode || kbName != null
            isActiveForKeyboard = shouldBeActive
            val listener = powerStateListener
            if (listener != null) {
                mainHandler.post { listener.invoke() }
            }
            if (shouldBeActive == lastPowerActiveState) return
            lastPowerActiveState = shouldBeActive

            if (shouldBeActive) {
                // Restore window-state-changed events for recents/screenshot tracking
                setAccessibilityEventTypes(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
                ShizukuBridge.setDaemonActive(true)
                syncKeepAliveService()
                scheduleRecentsWarmup(100L)
                Log.i(VERIFY_TAG, "power=ACTIVE kb=${kbName ?: "always_on"} reason=$reason")
            } else {
                // Deep battery standby: zero window events, unbind Shizuku UserService, drop RAM/GPU caches.
                // Keep KeepAliveService running (0% CPU, 0 wakelocks) so HyperOS never kills Accessibility
                // or InputDeviceListener while idle (matches Key Mapper's durability model).
                setAccessibilityEventTypes(0)
                stateMachine.resetAll()
                cancelPendingCaptures()
                cancelPendingPreWarm()
                cancelPendingHudReveal()
                mainHandler.removeCallbacks(refreshRecentsRunnable)
                lastRealForegroundPackage = null
                hudSessionId.incrementAndGet()
                hideHudNow()
                ShizukuBridge.setDaemonActive(false)
                ShizukuBridge.unbind()
                thumbnailCache.trimToSize(0)
                ThumbnailCache.releaseGpuResources()
                if (::metadataCache.isInitialized) metadataCache.trimToSize(0)
                Log.i(VERIFY_TAG, "power=STANDBY reason=$reason")
            }
        } catch (t: Throwable) {
            Log.e(VERIFY_TAG, "updateKeyboardPowerState guard caught: ${t.message}", t)
        }
    }

    private fun setAccessibilityEventTypes(eventTypes: Int) {
        try {
            val info = serviceInfo ?: return
            val desiredFlags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            if (info.eventTypes != eventTypes || info.flags != desiredFlags) {
                info.eventTypes = eventTypes
                info.flags = desiredFlags
                serviceInfo = info
            }
        } catch (t: Throwable) {
            Log.w(VERIFY_TAG, "setAccessibilityEventTypes warning: ${t.message}")
        }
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
        if (!isActiveForKeyboard) return
        if (!::hudController.isInitialized || !::prefs.isInitialized) return
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        try {
            val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
            val cls = event.className?.toString()

            if (hudController.isVisible()) {
                cancelPendingCaptures()
                return
            }

            // Non-app system surfaces (Home, App Drawer, Recents, SystemUI, SnapSwitch, non-launchable daemons)
            if (isNonAppWindow(pkg, cls)) {
                activeForegroundPackage = pkg
                isNonAppWindowActive = true
                cancelPendingCaptures()
                return
            }

            // Transient overlays (IME, Toast, VolumeDialog, PopupWindow): abort pending capture without clobbering fg app
            if (isLikelySystemOverlay(pkg, cls)) {
                cancelPendingCaptures()
                return
            }

            val prevPkg = lastRealForegroundPackage
            lastRealForegroundPackage = pkg
            activeForegroundPackage = pkg
            isNonAppWindowActive = false
            captureEpoch.incrementAndGet()
            fallbackTracker.recordForeground(pkg, cls)
            scheduleRecentsWarmup(RECENTS_WARMUP_DEBOUNCE_MS)

            if (prevPkg != null && prevPkg != pkg &&
                isActiveForKeyboard &&
                prefs.thumbnailsEnabled &&
                ShizukuBridge.getStatus() == ShizukuBridge.Status.CONNECTED
            ) {
                schedulePreWarmSnapshot(prevPkg)
            }

            // Tier-2 takeScreenshot() runs whenever a fresh Tier-1 TaskSnapshot isn't already available
            // (essential on non-root Shizuku HyperOS Android 16/17 where getTaskSnapshot is restricted).
            if (prefs.thumbnailsEnabled && !thumbnailCache.isFreshSnapshot(pkg, SNAPSHOT_FRESHNESS_MS)) {
                if (pkg != pendingCapturePackage || !capturePending) {
                    pendingCapturePackage = pkg
                    pendingRetryPackage = null
                    pendingRetryCount = 0
                    capturePending = true
                    mainHandler.removeCallbacks(captureRunnable)
                    mainHandler.removeCallbacks(captureRetryRunnable)
                    mainHandler.postDelayed(captureRunnable, SCREENSHOT_DEBOUNCE_MS)
                }
            } else if (capturePending) {
                cancelPendingCaptures()
            }
        } catch (t: Throwable) {
            Log.e(VERIFY_TAG, "onAccessibilityEvent guard caught: ${t.message}", t)
        }
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null || !::hudController.isInitialized || !::prefs.isInitialized) return false
        if (!isActiveForKeyboard) {
            // Self-heal wakeup if a real keyboard emits the trigger before InputDeviceListener fires
            if (event.deviceId > 0 && event.keyCode == prefs.triggerKey.keyCode) {
                updateKeyboardPowerState(reason = "key_wakeup")
            }
            if (!isActiveForKeyboard) return false
        }
        return try {
            handleKeyEventInternal(event)
        } catch (t: Throwable) {
            Log.e(VERIFY_TAG, "onKeyEvent guard caught: ${t.message}", t)
            false
        }
    }

    private fun handleKeyEventInternal(event: KeyEvent): Boolean {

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
                cancelPendingPreWarm()
                cancelPendingHudReveal()
                val sessionId = hudSessionId.incrementAndGet()
                // Pre-zero animation scales via oneway Binder IPC immediately (0ms cost on Alt release)
                if (prefs.zeroAnimSwitch) {
                    switchExecutor.execute { ShizukuBridge.prepareZeroAnim(8000) }
                }
                // Quick-tap Alt+Tab: delay HUD reveal by 65ms so rapid toggles switch with zero flash/blur
                pendingHudRevealSessionId = sessionId
                mainHandler.postDelayed(revealHudRunnable, HUD_REVEAL_DELAY_MS)
                refreshOpenHudAsync(sessionId)
                if (prefs.thumbnailsEnabled) {
                    fetchSnapshotsForTasksAsync(
                        tasks = activeTasks,
                        sessionId = sessionId,
                        priorityIndex = act.initialIndex.coerceAtLeast(0),
                        requireVisibleHud = false,
                        logHitRate = false
                    )
                }
            }

            is CycleStateMachine.Action.UpdateSelection -> {
                if (pendingHudRevealSessionId != -1L && !hudController.isVisible()) {
                    // User tapped Tab/arrow again inside 65ms -> reveal HUD immediately
                    cancelPendingHudReveal()
                    showHudNow(activeTasks, act.selectedIndex)
                } else {
                    hudController.updateSelection(act.selectedIndex)
                }
            }

            is CycleStateMachine.Action.CloseSelected -> {
                if (!hudController.isVisible() && stateMachine.isHudVisible) {
                    cancelPendingHudReveal()
                    showHudNow(activeTasks, act.selectedIndex)
                }
                handleCardClose(act.selectedIndex)
            }

            is CycleStateMachine.Action.CommitSelection -> {
                cancelPendingHudReveal()
                hudSessionId.incrementAndGet()
                val task = activeTasks.getOrNull(act.selectedIndex)
                if (task != null) {
                    // Dispatch switch on MAX_PRIORITY executor FIRST so Binder IPC runs in parallel with HUD hide
                    performSwitchAsync(task)
                }
                hideHudNow()
            }

            CycleStateMachine.Action.CancelHud -> {
                cancelPendingHudReveal()
                hudSessionId.incrementAndGet()
                hideHudNow()
                if (prefs.zeroAnimSwitch) {
                    switchExecutor.execute { ShizukuBridge.cancelZeroAnim() }
                }
            }
        }

        return result.consumed
    }

    private fun showHudNow(tasks: List<RecentTaskInfo>, selectedIndex: Int) {
        captureEpoch.incrementAndGet()
        cancelPendingPreWarm()
        hudController.show(tasks, selectedIndex, prefs.thumbnailsEnabled)
        stateMachine.setColumnsPerRow(hudController.getColumnsPerRow())
    }

    private fun hideHudNow() {
        lastHudHiddenElapsedMs = SystemClock.elapsedRealtime()
        captureEpoch.incrementAndGet()
        if (::hudController.isInitialized) {
            hudController.hide()
        }
    }

    private fun cancelPendingHudReveal() {
        pendingHudRevealSessionId = -1L
        mainHandler.removeCallbacks(revealHudRunnable)
    }

    override fun onInterrupt() {
        stateMachine.resetAll()
        cancelPendingHudReveal()
        hudSessionId.incrementAndGet()
        hideHudNow()
        if (::prefs.isInitialized && prefs.zeroAnimSwitch) {
            switchExecutor.execute { ShizukuBridge.cancelZeroAnim() }
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        try {
            stateMachine.resetAll()
            cancelPendingCaptures()
            cancelPendingPreWarm()
            cancelPendingHudReveal()
            hudSessionId.incrementAndGet()
            hideHudNow()
        } catch (t: Throwable) {
            Log.e(VERIFY_TAG, "onUnbind guard caught: ${t.message}", t)
        }
        return super.onUnbind(intent)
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
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                ThumbnailCache.releaseGpuResources()
                if (::metadataCache.isInitialized) {
                    metadataCache.trimToSize(16)
                }
            }
            Log.i(
                VERIFY_TAG,
                "onTrimMemory(level=$level) trimmed thumbs $before->${thumbnailCache.size()} " +
                    "bytes=${thumbnailCache.approximateByteCount()}"
            )
        }
    }

    override fun onDestroy() {
        unregisterInputDeviceListener()
        ShizukuBridge.removeStatusListener(shizukuConnectListener)
        ShizukuBridge.setDaemonActive(false)
        ShizukuBridge.unbind()
        KeepAliveService.stop(this)
        keyDebugListener = null
        powerStateListener = null
        if (receiverRegistered) {
            try {
                unregisterReceiver(verifyReceiver)
            } catch (_: Throwable) {
            }
            receiverRegistered = false
        }
        cancelPendingCaptures()
        cancelPendingPreWarm()
        cancelPendingHudReveal()
        mainHandler.removeCallbacksAndMessages(null)
        if (::prefs.isInitialized) {
            prefs.unregisterListener()
        }
        if (::hudController.isInitialized) {
            hudController.detach()
        }
        thumbnailCache.evictAll()
        ThumbnailCache.releaseGpuResources()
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
                captureEpoch.incrementAndGet()
                cancelPendingPreWarm()
                hudController.show(tasks, initial, prefs.thumbnailsEnabled)
                stateMachine.setColumnsPerRow(hudController.getColumnsPerRow())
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
            val tasks = if (shizukuTasks != null) {
                hasShizukuRecentsSnapshot = true
                reorderWithCurrentForeground(sanitizeRecentTasks(shizukuTasks, prefs.maxApps), prefs.maxApps)
            } else {
                hasShizukuRecentsSnapshot = false
                reorderWithCurrentForeground(
                    sanitizeRecentTasks(fallbackTracker.getRecentTasks(prefs.maxApps), prefs.maxApps),
                    prefs.maxApps
                )
            }
            warmRecentsCache = tasks
            thumbnailCache.retainPackages(tasks.mapTo(HashSet(tasks.size * 2)) { it.packageName })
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
                val label = if (::metadataCache.isInitialized) metadataCache.get(task.packageName).label else task.packageName
                Log.i(
                    VERIFY_TAG,
                    "  recent[$idx] taskId=${task.taskId} label=\"$label\" pkg=${task.packageName} " +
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
                    "kbOnly=${prefs.keyboardOnlyMode} kbActive=$isActiveForKeyboard kb=${connectedKeyboardName ?: "none"} " +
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

    private fun handleCardHover(index: Int) {
        if (!hudController.isVisible() || index !in activeTasks.indices) return
        if (stateMachine.isHudVisible) {
            stateMachine.setSelectedIndex(index)
        }
        hudController.updateSelectionFromHover(index)
    }

    private fun handleWheelScroll(delta: Int) {
        val count = activeTasks.size
        if (!hudController.isVisible() || count <= 1 || delta == 0) return
        val base = if (stateMachine.selectedIndex in 0 until count) stateMachine.selectedIndex else 0
        val next = (base + delta + count) % count
        if (stateMachine.isHudVisible) {
            stateMachine.setSelectedIndex(next)
        }
        hudController.updateSelection(next)
    }

    private fun handleCardClose(index: Int) {
        if (!hudController.isVisible() || index !in activeTasks.indices) return
        val task = activeTasks[index]
        val remaining = activeTasks.toMutableList().apply { removeAt(index) }
        activeTasks = remaining
        warmRecentsCache = warmRecentsCache.filterNot { it.packageName == task.packageName }
        fallbackTracker.remove(task.packageName)
        thumbnailCache.remove(task.packageName)

        recentsExecutor.execute {
            try {
                val ok = ShizukuBridge.removeTask(task.taskId, task.packageName)
                Log.i(VERIFY_TAG, "closeTask pkg=${task.packageName} taskId=${task.taskId} ok=$ok")
            } catch (t: Throwable) {
                Log.w(VERIFY_TAG, "closeTask failed pkg=${task.packageName}: ${t.message}")
            }
        }

        if (remaining.isEmpty()) {
            hudSessionId.incrementAndGet()
            stateMachine.onExternalDismiss()
            hideHudNow()
            if (prefs.zeroAnimSwitch) {
                switchExecutor.execute { ShizukuBridge.cancelZeroAnim() }
            }
            updatePerfTelemetry(switchMs = null, mode = null, recentsCount = 0)
            return
        }

        val nextIdx = index.coerceAtMost(remaining.lastIndex)
        if (stateMachine.isHudVisible) {
            stateMachine.updateItemCount(remaining.size)
            stateMachine.setSelectedIndex(nextIdx)
        }
        hudController.show(remaining, nextIdx, prefs.thumbnailsEnabled)
        stateMachine.setColumnsPerRow(hudController.getColumnsPerRow())
        updatePerfTelemetry(switchMs = null, mode = null, recentsCount = remaining.size)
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
        hideHudNow()
    }

    private fun handleOutsideTap() {
        hudSessionId.incrementAndGet()
        stateMachine.onExternalDismiss()
        hideHudNow()
        if (prefs.zeroAnimSwitch) {
            switchExecutor.execute { ShizukuBridge.cancelZeroAnim() }
        }
    }

    private fun getInstantRecentSnapshot(): List<RecentTaskInfo> {
        val max = prefs.maxApps
        val warm = warmRecentsCache
        // When Shizuku is the active source of truth, NEVER merge stale Accessibility history
        if (ShizukuBridge.getStatus() == ShizukuBridge.Status.CONNECTED && hasShizukuRecentsSnapshot) {
            return reorderWithCurrentForeground(warm, max)
        }
        if (warm.isNotEmpty()) {
            return reorderWithCurrentForeground(warm, max)
        }
        return sanitizeRecentTasks(fallbackTracker.getRecentTasks(max), max)
    }

    private fun refreshOpenHudAsync(sessionId: Long) {
        recentsExecutor.execute {
            try {
                val fresh = fetchRecentsBlocking(prefs.maxApps)
                warmRecentsCache = fresh
                if (fresh.isNotEmpty() || ShizukuBridge.getStatus() == ShizukuBridge.Status.CONNECTED) {
                    thumbnailCache.retainPackages(fresh.mapTo(HashSet(fresh.size * 2)) { it.packageName })
                }
                updatePerfTelemetry(switchMs = null, mode = null, recentsCount = fresh.size)
                mainHandler.post {
                    if (hudSessionId.get() != sessionId) return@post
                    if (!hudController.isVisible() && !stateMachine.isHudVisible) return@post
                    if (hasSameTaskOrder(fresh, activeTasks)) {
                        // Ignore timestamp-only drift so open HUD never flickers/re-lays out
                        activeTasks = fresh
                        return@post
                    }
                    activeTasks = fresh
                    stateMachine.updateItemCount(fresh.size)
                    if (hudController.isVisible()) {
                        showHudNow(fresh, stateMachine.selectedIndex)
                    }
                    if (prefs.thumbnailsEnabled && fresh.isNotEmpty()) {
                        fetchSnapshotsForTasksAsync(
                            tasks = fresh,
                            sessionId = sessionId,
                            priorityIndex = stateMachine.selectedIndex.coerceAtLeast(0),
                            requireVisibleHud = false,
                            logHitRate = false
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.e(VERIFY_TAG, "refreshOpenHudAsync guard caught: ${t.message}", t)
            }
        }
    }

    private fun hasSameTaskOrder(a: List<RecentTaskInfo>, b: List<RecentTaskInfo>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (a[i].packageName != b[i].packageName || a[i].taskId != b[i].taskId) return false
        }
        return true
    }

    private fun fetchRecentsBlocking(maxCount: Int): List<RecentTaskInfo> {
        val shizukuTasks = ShizukuBridge.getRecentTasks(maxCount)
        if (shizukuTasks != null) {
            // Single source of truth: NEVER merge stale Accessibility history when Shizuku responded
            hasShizukuRecentsSnapshot = true
            val sanitized = sanitizeRecentTasks(shizukuTasks, maxCount)
            return reorderWithCurrentForeground(sanitized, maxCount)
        }
        hasShizukuRecentsSnapshot = false
        val sanitizedFallback = sanitizeRecentTasks(fallbackTracker.getRecentTasks(maxCount), maxCount)
        return reorderWithCurrentForeground(sanitizedFallback, maxCount)
    }

    private fun sanitizeRecentTasks(
        tasks: List<RecentTaskInfo>,
        maxCount: Int
    ): List<RecentTaskInfo> {
        if (tasks.isEmpty() || maxCount <= 0) return emptyList()
        val excluded = buildExcludedPackages()
        val out = ArrayList<RecentTaskInfo>(minOf(tasks.size, maxCount))
        val seen = HashSet<String>(minOf(tasks.size, maxCount) * 2)
        for (task in tasks) {
            if (out.size >= maxCount) break
            val pkg = task.packageName
            if (RecentsParser.isExcludedPackage(pkg, excluded)) continue
            if (!isUserLaunchablePackage(pkg)) continue
            if (!seen.add(pkg)) continue
            out.add(task)
        }
        return out
    }

    private fun reorderWithCurrentForeground(
        tasks: List<RecentTaskInfo>,
        maxCount: Int
    ): List<RecentTaskInfo> {
        if (isNonAppWindowActive || tasks.isEmpty()) {
            return tasks.take(maxCount)
        }
        val fg = activeForegroundPackage
        if (fg.isNullOrBlank() || RecentsParser.isExcludedPackage(fg, buildExcludedPackages())) {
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
            try {
                val switchedViaShizuku = ShizukuBridge.switchToApp(
                    taskId = task.taskId,
                    componentName = task.componentName,
                    packageName = task.packageName,
                    zeroAnim = prefs.zeroAnimSwitch,
                    restoreDelayMs = SnapSwitchPrefs.OPTIMAL_RESTORE_DELAY_MS
                )

                val mode = if (switchedViaShizuku) {
                    "shizuku"
                } else {
                    fallbackSwitchToApp(task.packageName)
                    "fallback"
                }

                val elapsedMs = SystemClock.elapsedRealtime() - tDispatch
                updatePerfTelemetry(switchMs = elapsedMs, mode = mode, recentsCount = warmRecentsCache.size)
            } catch (t: Throwable) {
                Log.e(VERIFY_TAG, "performSwitchAsync guard caught: ${t.message}", t)
            }
        }
    }

    private fun updatePerfTelemetry(switchMs: Long?, mode: String?, recentsCount: Int) {
        val current = lastPerfSummary
        val switchPart = if (switchMs != null && mode != null) {
            "Switch: ${switchMs}ms ($mode)"
        } else {
            current.substringBefore(" •", "Switch: --")
        }
        val thumbHits = warmRecentsCache.count {
            thumbnailCache.get(it.taskId, it.packageName) != null
        }
        val summary = "$switchPart • Recents: $recentsCount • Thumbs: $thumbHits/$recentsCount"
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
        captureEpoch.incrementAndGet()
        capturePending = false
        pendingCapturePackage = null
        pendingRetryPackage = null
        pendingRetryCount = 0
        mainHandler.removeCallbacks(captureRunnable)
        mainHandler.removeCallbacks(captureRetryRunnable)
    }

    private fun schedulePreWarmSnapshot(packageName: String) {
        pendingPreWarmPackage = packageName
        mainHandler.removeCallbacks(preWarmSnapshotRunnable)
        mainHandler.postDelayed(preWarmSnapshotRunnable, PRE_WARM_SNAPSHOT_DEBOUNCE_MS)
    }

    private fun cancelPendingPreWarm() {
        pendingPreWarmPackage = null
        mainHandler.removeCallbacks(preWarmSnapshotRunnable)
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

        val cardsPerPage = hudController.getCardsPerPage()
        val t0 = SystemClock.elapsedRealtime()

        snapshotExecutor.execute {
            try {
                if (!prefs.thumbnailsEnabled) return@execute
                if (requireVisibleHud && hudSessionId.get() != sessionId) return@execute
                val ordered = buildPriorityOrder(tasks, priorityIndex, cardsPerPage)

                // Pass 1: preload persisted disk previews together (< 5ms) before Binder snapshot IPC
                for (task in ordered) {
                    if (!prefs.thumbnailsEnabled) return@execute
                    if (requireVisibleHud && hudSessionId.get() != sessionId) return@execute
                    if (thumbnailCache.get(task.taskId, task.packageName) == null) {
                        val diskBmp = thumbnailCache.loadFromDiskIfPresent(task.taskId, task.packageName)
                        if (diskBmp != null) {
                            mainHandler.post {
                                if (hudController.isVisible() && hudSessionId.get() == sessionId) {
                                    hudController.updateCardThumbnail(
                                        packageName = task.packageName,
                                        bitmap = diskBmp,
                                        animateCrossfade = true
                                    )
                                }
                            }
                        }
                    }
                }

                // Filter tasks needing Binder TaskSnapshot IPC (preserving visible-page-first order)
                val candidates = ordered.filter {
                    it.taskId > 0 && !thumbnailCache.isFreshSnapshot(it.packageName, SNAPSHOT_FRESHNESS_MS)
                }

                if (candidates.isEmpty()) {
                    if (logHitRate) {
                        val elapsed = SystemClock.elapsedRealtime() - t0
                        mainHandler.post {
                            Log.i(
                                VERIFY_TAG,
                                "verify=thumbnails fetched=0 elapsedMs=$elapsed " +
                                    "thumbs=[${formatThumbBreakdown(tasks)}] " +
                                    "pagination=[${hudController.getPaginationSummary()}] " +
                                    "diag=[${ShizukuBridge.getDiagnostics()}]"
                            )
                        }
                    }
                    return@execute
                }

                val fetchedCount = AtomicInteger(0)
                val toPersist = Collections.synchronizedList(
                    ArrayList<Pair<String, android.graphics.Bitmap>>(candidates.size)
                )
                val remaining = AtomicInteger(candidates.size)

                val finalizeBatch = {
                    try {
                        // Pass 3: persist updated snapshots to disk AFTER all cards are pushed to UI
                        val snapshotList = synchronized(toPersist) { toPersist.toList() }
                        for ((pkg, bmp) in snapshotList) {
                            thumbnailCache.persistToDisk(pkg, bmp)
                        }
                        if (logHitRate) {
                            val elapsed = SystemClock.elapsedRealtime() - t0
                            val fetched = fetchedCount.get()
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
                    } catch (t: Throwable) {
                        Log.e(VERIFY_TAG, "fetchSnapshotsForTasksAsync finalize guard caught: ${t.message}", t)
                    }
                }

                // Pass 2: fetch fresh system TaskSnapshot across the 2-thread pool (visible page first)
                for (task in candidates) {
                    snapshotExecutor.execute {
                        try {
                            if (!prefs.thumbnailsEnabled) return@execute
                            if (requireVisibleHud && hudSessionId.get() != sessionId) return@execute
                            if (task.taskId <= 0) return@execute
                            // System TaskSnapshot always wins over Tier-2 screenshots & disk cache
                            if (thumbnailCache.isFreshSnapshot(task.packageName, SNAPSHOT_FRESHNESS_MS)) return@execute

                            val hb = ShizukuBridge.getTaskSnapshotBuffer(task.taskId) ?: return@execute
                            var bmp = ThumbnailCache.decodeAndDownscale(hb, null)

                            // Only fall back to Shizuku-side JPEG encoding when a buffer existed but local decode failed
                            if (bmp == null) {
                                val bytes = ShizukuBridge.getTaskThumbnail(
                                    taskId = task.taskId,
                                    maxWidth = ThumbnailCache.MAX_WIDTH,
                                    maxHeight = ThumbnailCache.MAX_HEIGHT
                                )
                                if (bytes != null && bytes.isNotEmpty()) {
                                    bmp = ThumbnailCache.decodeCompressedBytes(bytes)
                                }
                            }

                            val finalBmp = bmp ?: return@execute
                            thumbnailCache.put(
                                taskId = task.taskId,
                                packageName = task.packageName,
                                bitmap = finalBmp,
                                source = ThumbnailCache.ThumbSource.SNAPSHOT
                            )
                            toPersist.add(task.packageName to finalBmp)
                            fetchedCount.incrementAndGet()

                            mainHandler.post {
                                if (hudController.isVisible() && hudSessionId.get() == sessionId) {
                                    hudController.updateCardThumbnail(
                                        packageName = task.packageName,
                                        bitmap = finalBmp,
                                        animateCrossfade = true
                                    )
                                }
                            }
                        } catch (t: Throwable) {
                            Log.e(VERIFY_TAG, "fetchSnapshotsForTasksAsync task guard caught: ${t.message}", t)
                        } finally {
                            if (remaining.decrementAndGet() == 0) {
                                finalizeBatch()
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(VERIFY_TAG, "fetchSnapshotsForTasksAsync guard caught: ${t.message}", t)
            }
        }
    }

    private fun buildPriorityOrder(
        tasks: List<RecentTaskInfo>,
        priorityIndex: Int,
        cardsPerPage: Int
    ): List<RecentTaskInfo> {
        if (tasks.size <= 1) return tasks
        val center = priorityIndex.coerceIn(0, tasks.lastIndex)
        val visibleRange = HudPaginator.visiblePageRange(tasks.size, center, cardsPerPage)
        val ordered = ArrayList<RecentTaskInfo>(tasks.size)

        fun addCenteredFromRange(range: IntRange, pivot: Int) {
            if (range.isEmpty()) return
            val localCenter = pivot.coerceIn(range.first, range.last)
            ordered.add(tasks[localCenter])
            var offset = 1
            while (true) {
                val right = localCenter + offset
                val left = localCenter - offset
                var added = false
                if (right <= range.last) {
                    ordered.add(tasks[right])
                    added = true
                }
                if (left >= range.first) {
                    ordered.add(tasks[left])
                    added = true
                }
                if (!added) break
                offset++
            }
        }

        // Visible page first, centered around selected card
        addCenteredFromRange(visibleRange, center)

        // Off-screen cards next, expanding outward from the visible page edges
        var leftIdx = visibleRange.first - 1
        var rightIdx = visibleRange.last + 1
        while (ordered.size < tasks.size) {
            if (rightIdx < tasks.size) {
                ordered.add(tasks[rightIdx])
                rightIdx++
            }
            if (leftIdx >= 0) {
                ordered.add(tasks[leftIdx])
                leftIdx--
            }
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
        if (!prefs.thumbnailsEnabled ||
            hudController.isVisible() ||
            isNonAppWindowActive ||
            activeForegroundPackage != targetPkg ||
            thumbnailCache.isFreshSnapshot(targetPkg, SNAPSHOT_FRESHNESS_MS)
        ) {
            return
        }
        val sinceHudHide = if (lastHudHiddenElapsedMs > 0L) {
            SystemClock.elapsedRealtime() - lastHudHiddenElapsedMs
        } else {
            POST_HUD_SCREENSHOT_COOLDOWN_MS
        }
        if (sinceHudHide < POST_HUD_SCREENSHOT_COOLDOWN_MS) {
            // Reschedule for the remaining cooldown instead of dropping the capture permanently
            val waitMs = (POST_HUD_SCREENSHOT_COOLDOWN_MS - sinceHudHide).coerceAtLeast(80L)
            pendingCapturePackage = targetPkg
            capturePending = true
            mainHandler.removeCallbacks(captureRunnable)
            mainHandler.postDelayed(captureRunnable, waitMs)
            return
        }
        if (!isCapturingScreenshot.compareAndSet(false, true)) return
        val expectedEpoch = captureEpoch.get()

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            // Double-check epoch and foreground state AFTER capture before decoding or caching
                            if (!prefs.thumbnailsEnabled ||
                                captureEpoch.get() != expectedEpoch ||
                                hudController.isVisible() ||
                                isNonAppWindowActive ||
                                activeForegroundPackage != targetPkg ||
                                thumbnailCache.isFreshSnapshot(targetPkg, SNAPSHOT_FRESHNESS_MS)
                            ) {
                                try {
                                    screenshot.hardwareBuffer.close()
                                } catch (_: Throwable) {
                                }
                                return
                            }
                            val bmp = ThumbnailCache.decodeAndDownscale(
                                screenshot.hardwareBuffer,
                                screenshot.colorSpace
                            )
                            if (bmp != null &&
                                prefs.thumbnailsEnabled &&
                                captureEpoch.get() == expectedEpoch &&
                                !hudController.isVisible() &&
                                !isNonAppWindowActive &&
                                activeForegroundPackage == targetPkg &&
                                !thumbnailCache.isFreshSnapshot(targetPkg, SNAPSHOT_FRESHNESS_MS)
                            ) {
                                val taskId = warmRecentsCache.firstOrNull {
                                    it.packageName == targetPkg
                                }?.taskId ?: -1
                                thumbnailCache.put(
                                    taskId = taskId,
                                    packageName = targetPkg,
                                    bitmap = bmp,
                                    source = ThumbnailCache.ThumbSource.SCREENSHOT
                                )
                                thumbnailCache.persistToDisk(targetPkg, bmp)
                            }
                        } catch (t: Throwable) {
                            Log.w(VERIFY_TAG, "captureThumbnail onSuccess guard: ${t.message}")
                        } finally {
                            isCapturingScreenshot.set(false)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        isCapturingScreenshot.set(false)
                        if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT &&
                            retryCount < 2 &&
                            prefs.thumbnailsEnabled &&
                            !hudController.isVisible() &&
                            !isNonAppWindowActive &&
                            activeForegroundPackage == targetPkg
                        ) {
                            pendingRetryPackage = targetPkg
                            pendingRetryCount = retryCount + 1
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

    private fun isNonAppWindow(pkg: String, cls: String?): Boolean {
        if (pkg == packageName) return true
        if (RecentsParser.isExcludedPackage(pkg, buildExcludedPackages())) return true
        if (cls != null) {
            val lowerCls = cls.lowercase()
            if (lowerCls.contains("recents") ||
                lowerCls.contains("overview") ||
                lowerCls.contains("launcher") ||
                lowerCls.contains("appdrawer") ||
                lowerCls.contains("taskstack") ||
                lowerCls.contains("recentapps")
            ) {
                return true
            }
        }
        return !isUserLaunchablePackage(pkg)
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
        val pkg = try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
        } catch (_: Throwable) {
            null
        }
        cachedHomePackage = pkg
        cachedHomeResolvedAtMs = now
        return pkg
    }

    private fun isUserLaunchablePackage(pkg: String): Boolean {
        if (pkg.isBlank()) return false
        val now = SystemClock.elapsedRealtime()
        launchableCache[pkg]?.let { (launchable, cachedAt) ->
            if ((now - cachedAt) < LAUNCHABLE_CACHE_TTL_MS) return launchable
        }
        val launchable = try {
            packageManager.getLaunchIntentForPackage(pkg) != null
        } catch (_: Throwable) {
            false
        }
        if (launchableCache.size > 128) {
            launchableCache.clear()
        }
        launchableCache[pkg] = launchable to now
        return launchable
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
        if (cls != null) {
            val lowerCls = cls.lowercase()
            if (cls.contains("Toast") ||
                cls.contains("VolumeDialog") ||
                cls.contains("InputMethod") ||
                cls.contains("PopupWindow") ||
                lowerCls.contains("searchoverlay") ||
                lowerCls.contains("assistant") ||
                lowerCls.contains("voicesearch") ||
                lowerCls.contains("lensoverlay")
            ) {
                return true
            }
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
        private const val POST_HUD_SCREENSHOT_COOLDOWN_MS = 350L
        private const val SCREENSHOT_RETRY_DELAY_MS = 1050L
        private const val PRE_WARM_SNAPSHOT_DEBOUNCE_MS = 200L
        private const val RECENTS_WARMUP_DEBOUNCE_MS = 100L
        private const val HUD_REVEAL_DELAY_MS = 65L
        private const val SNAPSHOT_FRESHNESS_MS = 4000L
        private const val WARMUP_SNAPSHOT_COUNT = 12
        private const val LAUNCHABLE_CACHE_TTL_MS = 30_000L

        @Volatile
        var instance: SnapSwitchAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null
    }
}
