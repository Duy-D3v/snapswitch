package com.snapswitch.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.snapswitch.BuildConfig
import com.snapswitch.SnapSwitchApp
import com.snapswitch.core.AccessibilityHealer
import com.snapswitch.core.AppUpdater
import com.snapswitch.core.HardwareKeyboardDetector
import com.snapswitch.core.SnapSwitchPrefs
import com.snapswitch.core.TriggerKey
import com.snapswitch.service.SnapSwitchAccessibilityService
import com.snapswitch.shizuku.ShizukuBridge
import java.io.File
import kotlin.math.roundToInt

/**
 * Minimalist dark Settings UI built purely with Android Views (zero Compose/Material3/AppCompat).
 */
class MainActivity : Activity() {

    private lateinit var prefs: SnapSwitchPrefs
    private var density: Float = 1f

    private lateinit var keyboardStatusBadge: TextView
    private lateinit var keyboardSubtitleView: TextView
    private lateinit var engineStatusBadge: TextView
    private lateinit var engineSubtitleView: TextView
    private lateinit var a11yStatusBadge: TextView
    private lateinit var a11yActionBtn: TextView
    private lateinit var a11ySubtitleView: TextView
    private lateinit var shizukuStatusBadge: TextView
    private lateinit var shizukuActionBtn: TextView
    private lateinit var updateStatusBadge: TextView
    private lateinit var updateSubtitleView: TextView
    private lateinit var updateActionBtn: TextView

    private var availableRelease: AppUpdater.ReleaseInfo? = null
    private var downloadedApkFile: File? = null
    private var isUpdateBusy: Boolean = false
    private var isA11yActionBusy: Boolean = false
    private var autoHealAttempted: Boolean = false
    private var autoShizukuGrantTriggered: Boolean = false

    private val triggerOptionViews = LinkedHashMap<TriggerKey, TextView>()
    private val maxAppsOptionViews = LinkedHashMap<Int, TextView>()

    private lateinit var zeroAnimSwitch: Switch
    private lateinit var thumbnailsSwitch: Switch
    private lateinit var keepAliveSwitch: Switch
    private lateinit var keyboardOnlySwitch: Switch
    private lateinit var keyMonitorText: TextView

    private var rootContentView: View? = null
    private var systemBarsRunnable: Runnable? = null
    private var inputManager: InputManager? = null
    private var inputListenerRegistered: Boolean = false
    private val uiHandler = Handler(Looper.getMainLooper())

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) { uiHandler.post { refreshStatusIndicators() } }
        override fun onInputDeviceRemoved(deviceId: Int) { uiHandler.post { refreshStatusIndicators() } }
        override fun onInputDeviceChanged(deviceId: Int) { uiHandler.post { refreshStatusIndicators() } }
    }

    private val powerStateListener: () -> Unit = {
        runOnUiThread {
            if (!isFinishing && !isDestroyed && ::a11yStatusBadge.isInitialized) {
                refreshStatusIndicators()
            }
        }
    }

    private val shizukuStatusListener: (ShizukuBridge.Status) -> Unit = {
        runOnUiThread {
            if (!isFinishing && !isDestroyed && ::a11yStatusBadge.isInitialized) {
                val svc = SnapSwitchAccessibilityService.instance
                val a11yBroken = svc == null || !svc.hasKeyFilterCapability
                if (a11yBroken &&
                    !autoShizukuGrantTriggered &&
                    !isA11yActionBusy &&
                    prefs.autoHealAccessibility &&
                    ShizukuBridge.hasPermission() &&
                    !AccessibilityHealer.hasWriteSecureSettings(this)
                ) {
                    autoShizukuGrantTriggered = true
                    runShizukuAccessibilityFix(enableOrRestart = true, showSuccessToast = true)
                }
                refreshStatusIndicators()
            }
        }
    }

    private val keyDebugListener: (String) -> Unit = { summary ->
        runOnUiThread {
            if (!isFinishing && !isDestroyed && ::keyMonitorText.isInitialized) {
                keyMonitorText.text = summary
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        density = resources.displayMetrics.density
        prefs = SnapSwitchPrefs(this)
        AppUpdater.cleanupStaleApks(this)

        val root = buildContentView()
        rootContentView = root
        setContentView(root)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val sysBars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(sysBars.left, sysBars.top, sysBars.right, sysBars.bottom)
            insets
        }
        root.requestApplyInsets()

        configureSystemBars()

        // Process-wide Shizuku listeners are registered in SnapSwitchApp.onCreate() so
        // MainActivity can still auto-enable Accessibility via Shizuku when the service is dead.
        ShizukuBridge.ensureInitialized()
        ShizukuBridge.addStatusListener(shizukuStatusListener)

        try {
            handleVerifyIntentIfPresent(intent)
        } catch (t: Throwable) {
            Log.w(SnapSwitchAccessibilityService.VERIFY_TAG, "handleVerifyIntent failed: ${t.message}")
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        try {
            handleVerifyIntentIfPresent(intent)
        } catch (t: Throwable) {
            Log.w(SnapSwitchAccessibilityService.VERIFY_TAG, "handleVerifyIntent failed: ${t.message}")
        }
    }

    override fun onResume() {
        super.onResume()
        prefs.reload()
        refreshStatusIndicators()
        syncControlsFromPrefs()
        val svc = SnapSwitchAccessibilityService.instance
        svc?.setKeyDebugListener(keyDebugListener)
        svc?.setPowerStateListener(powerStateListener)
        if (!inputListenerRegistered) {
            try {
                val im = getSystemService(Context.INPUT_SERVICE) as? InputManager
                im?.registerInputDeviceListener(inputDeviceListener, uiHandler)
                inputManager = im
                inputListenerRegistered = im != null
            } catch (_: Throwable) {
            }
        }
        // Silently self-heal if HyperOS dropped Accessibility while WRITE_SECURE_SETTINGS is granted
        val a11yBroken = svc == null || !svc.hasKeyFilterCapability
        if (a11yBroken &&
            prefs.autoHealAccessibility &&
            !autoHealAttempted &&
            AccessibilityHealer.hasWriteSecureSettings(this) &&
            AccessibilityHealer.isListedInSecureSettings(this)
        ) {
            autoHealAttempted = true
            val appCtx = applicationContext
            Thread({
                val ok = AccessibilityHealer.enableOrRestartViaSecureSettings(
                    context = appCtx,
                    forceRestart = true
                )
                if (ok) {
                    uiHandler.postDelayed({
                        if (!isFinishing && !isDestroyed) {
                            refreshStatusIndicators()
                        }
                    }, 500L)
                }
            }, "SnapSwitch-ResumeHeal").apply { isDaemon = true }.start()
        }
        // Keep KeepAliveService running even during Keyboard Standby so HyperOS never kills the daemon
        if (prefs.keepAliveEnabled &&
            !com.snapswitch.service.KeepAliveService.isRunning &&
            (svc != null || AccessibilityHealer.hasWriteSecureSettings(this))
        ) {
            com.snapswitch.service.KeepAliveService.start(this)
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // Move task to back instead of destroying Activity so HyperOS never reaps the daemon process
        moveTaskToBack(true)
    }

    override fun onPause() {
        if (inputListenerRegistered) {
            try {
                inputManager?.unregisterInputDeviceListener(inputDeviceListener)
            } catch (_: Throwable) {
            }
            inputListenerRegistered = false
            inputManager = null
        }
        SnapSwitchAccessibilityService.instance?.setKeyDebugListener(null)
        SnapSwitchAccessibilityService.instance?.setPowerStateListener(null)
        super.onPause()
    }

    override fun onDestroy() {
        SnapSwitchAccessibilityService.instance?.setKeyDebugListener(null)
        SnapSwitchAccessibilityService.instance?.setPowerStateListener(null)
        uiHandler.removeCallbacksAndMessages(null)
        ShizukuBridge.removeStatusListener(shizukuStatusListener)
        systemBarsRunnable?.let { runnable ->
            try {
                window?.decorView?.removeCallbacks(runnable)
            } catch (_: Throwable) {
            }
        }
        systemBarsRunnable = null
        rootContentView?.setOnApplyWindowInsetsListener(null)
        rootContentView = null
        triggerOptionViews.clear()
        maxAppsOptionViews.clear()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun configureSystemBars() {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                window.statusBarColor = COLOR_BG
                window.navigationBarColor = COLOR_BG
            }
            val decor = window.decorView
            val runnable = Runnable {
                if (isFinishing || isDestroyed) return@Runnable
                try {
                    window.insetsController?.setSystemBarsAppearance(
                        0,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    )
                } catch (_: Throwable) {
                }
            }
            systemBarsRunnable = runnable
            decor.post(runnable)
        } catch (_: Throwable) {
        }
    }

    private fun handleVerifyIntentIfPresent(intent: Intent?) {
        val verifyMode = intent?.getStringExtra(SnapSwitchAccessibilityService.EXTRA_VERIFY)
            ?: intent?.getStringExtra(SnapSwitchAccessibilityService.EXTRA_MODE)
            ?: return

        val svc = SnapSwitchAccessibilityService.instance
        if (svc != null) {
            svc.handleVerifyCommand(verifyMode)
        } else {
            val winAnim = Settings.Global.getString(contentResolver, Settings.Global.WINDOW_ANIMATION_SCALE)
            val transAnim = Settings.Global.getString(contentResolver, Settings.Global.TRANSITION_ANIMATION_SCALE)
            Log.i(
                SnapSwitchAccessibilityService.VERIFY_TAG,
                "verify=$verifyMode a11y=disabled shizuku=${ShizukuBridge.getStatus()} " +
                    "winAnim=$winAnim transAnim=$transAnim"
            )
        }
    }

    private fun buildContentView(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(COLOR_BG)
            isFillViewport = true
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(28), dp(20), dp(36))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Constrain max width cleanly for landscape tablets and freeform windows
        val contentColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val availableWidth = (resources.displayMetrics.widthPixels - dp(40)).coerceAtLeast(dp(220))
            val maxWidth = minOf(availableWidth, dp(640))
            layoutParams = LinearLayout.LayoutParams(maxWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // Header
        contentColumn.addView(buildHeader())

        // Optional crash diagnostics banner if previous run crashed
        val lastCrash = SnapSwitchApp.readLastCrash(this)
        if (!lastCrash.isNullOrBlank()) {
            contentColumn.addView(buildCrashBanner(lastCrash))
        }

        // Section 1: System Status & Permissions
        contentColumn.addView(sectionLabel("SYSTEM STATUS & PERMISSIONS"))
        contentColumn.addView(buildStatusCard())

        // Section 2: Switcher Behavior
        contentColumn.addView(sectionLabel("SWITCHER BEHAVIOR"))
        contentColumn.addView(buildBehaviorCard())

        // Primary Preview CTA
        contentColumn.addView(buildPreviewButton())

        // Compact live hardware key monitor (active only while settings screen is open)
        keyMonitorText = TextView(this).apply {
            text = "Key Monitor: waiting for hardware key..."
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(COLOR_CARD_BG)
                setStroke(dp(1), COLOR_CARD_BORDER)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12)
            }
        }
        contentColumn.addView(keyMonitorText)

        // Subtle footer hint for Windows shortcuts & Key Mapper coexistence
        contentColumn.addView(
            TextView(this).apply {
                text = "Shortcuts: Alt+Tab quick-tap / hold  •  ↑↓←→ arrows  •  Hover / scroll wheel  •  × / Delete / middle-click close  •  Esc cancel\n" +
                    "Key Mapper compatible: Alt+C/T/G/E/Y/F4 pass through untouched."
                setTextColor(COLOR_TEXT_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setLineSpacing(dp(4).toFloat(), 1f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(16)
                }
            }
        )

        outer.addView(contentColumn)
        scroll.addView(outer)
        return scroll
    }

    private fun buildHeader(): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(20)
            }

            addView(
                TextView(this@MainActivity).apply {
                    text = "SnapSwitch"
                    setTextColor(COLOR_TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                }
            )
            addView(
                TextView(this@MainActivity).apply {
                    text = "Zero-lag Alt+Tab switcher  •  v${BuildConfig.VERSION_NAME}"
                    setTextColor(COLOR_TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(4) }
                }
            )
        }
    }

    private fun buildCrashBanner(fullTrace: String): View {
        val preview = fullTrace.lineSequence().take(12).joinToString("\n")
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(0xFF261519.toInt())
                setStroke(dp(1), 0x66F87171)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(12)
            }
        }

        card.addView(
            TextView(this).apply {
                text = "Last Crash Log"
                setTextColor(0xFFFCA5A5.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
        )

        card.addView(
            TextView(this).apply {
                text = preview
                setTextColor(COLOR_TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(8)
                    bottomMargin = dp(12)
                }
            }
        )

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val copyBtn = TextView(this).apply {
            text = "Copy Log"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(COLOR_BUTTON_BG)
                setStroke(dp(1), COLOR_CARD_BORDER)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("SnapSwitch Crash Log", fullTrace))
                    Toast.makeText(this@MainActivity, "Crash log copied", Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) {
                }
            }
        }

        val dismissBtn = TextView(this).apply {
            text = "Dismiss"
            setTextColor(0xFFFCA5A5.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(0x33F87171)
            }
            setOnClickListener {
                SnapSwitchApp.clearLastCrash(this@MainActivity)
                card.visibility = View.GONE
            }
        }

        btnRow.addView(copyBtn)
        btnRow.addView(dismissBtn)
        card.addView(btnRow)
        return card
    }

    private fun buildStatusCard(): View {
        val card = createCardContainer()

        // Row 0a: Hardware Keyboard
        keyboardStatusBadge = createStatusBadge()
        val (kbRow, _, kbSub) = createActionRowWithRefs(
            title = "Hardware Keyboard",
            subtitle = "Checking Bluetooth, USB, and Pogo keyboard...",
            badge = keyboardStatusBadge,
            buttonText = "Refresh",
            onClick = {
                SnapSwitchAccessibilityService.instance?.refreshKeyboardPowerStateNow()
                refreshStatusIndicators()
            }
        )
        keyboardSubtitleView = kbSub
        card.addView(kbRow)
        card.addView(createDivider())

        // Row 0b: SnapSwitch Engine
        engineStatusBadge = createStatusBadge()
        val (engineRow, engineSub) = createStatusInfoRow(
            title = "SnapSwitch Engine",
            subtitle = "Checking service state...",
            badge = engineStatusBadge
        )
        engineSubtitleView = engineSub
        card.addView(engineRow)
        card.addView(createDivider())

        // Row 1: Accessibility Service
        a11yStatusBadge = createStatusBadge()
        val (a11yRow, a11yBtn, a11ySub) = createActionRowWithRefs(
            title = "Accessibility Service",
            subtitle = "Captures hardware Alt+Tab & displays HUD",
            badge = a11yStatusBadge,
            buttonText = "Accessibility",
            onClick = { handleAccessibilityAction() }
        )
        a11yActionBtn = a11yBtn
        a11ySubtitleView = a11ySub
        card.addView(a11yRow)
        card.addView(createDivider())

        // Row 2: Shizuku Bridge
        shizukuStatusBadge = createStatusBadge()
        val (shizukuRow, shizukuBtn) = createActionRowWithButtonRef(
            title = "Shizuku Binder Service",
            subtitle = "Instant task switching & real recents (non-root)",
            badge = shizukuStatusBadge,
            buttonText = "Authorize",
            onClick = { handleShizukuAction() }
        )
        shizukuActionBtn = shizukuBtn
        card.addView(shizukuRow)
        card.addView(createDivider())

        // Row 3: HyperOS Autostart, Pop-up & Battery
        card.addView(
            createActionRow(
                title = "HyperOS Autostart & Battery",
                subtitle = "Enable Autostart, Display pop-up windows in background & Battery → No restrictions",
                badge = null,
                buttonText = "App Info",
                onClick = { openAppInfoSettings() }
            )
        )
        card.addView(createDivider())

        // Row 4: In-App Update from GitHub Releases
        updateStatusBadge = createStatusBadge()
        styleStatusBadge(updateStatusBadge, "v${BuildConfig.VERSION_NAME}", ok = true)
        val (updateRow, updateBtn, updateSub) = createActionRowWithRefs(
            title = "App Update",
            subtitle = "Check GitHub Releases & install updates in-app",
            badge = updateStatusBadge,
            buttonText = "Check",
            onClick = { handleUpdateAction() }
        )
        updateActionBtn = updateBtn
        updateSubtitleView = updateSub
        card.addView(updateRow)

        return card
    }

    private fun buildBehaviorCard(): View {
        val card = createCardContainer()

        // 1. Trigger Key
        card.addView(
            settingBlockTitle(
                "Trigger Shortcut",
                "Switch to Alt+Grave or Alt+Q if HyperOS intercepts Alt+Tab"
            )
        )
        card.addView(buildTriggerSelector())
        card.addView(createDivider())

        // 2. Zero-Anim Switch
        zeroAnimSwitch = createSwitch(prefs.zeroAnimSwitch) { checked ->
            prefs.setZeroAnimSwitch(checked)
        }
        card.addView(
            createToggleRow(
                title = "Zero-Animation Switch",
                subtitle = "Instant ~0ms switching (auto-zeroes transition animations)",
                toggle = zeroAnimSwitch
            )
        )
        card.addView(createDivider())

        // 3. Live Thumbnails
        thumbnailsSwitch = createSwitch(prefs.thumbnailsEnabled) { checked ->
            prefs.setThumbnailsEnabled(checked)
        }
        card.addView(
            createToggleRow(
                title = "Live Preview Thumbnails",
                subtitle = "TaskSnapshot + RGB_565 cache (trimmed automatically on low RAM)",
                toggle = thumbnailsSwitch
            )
        )
        card.addView(createDivider())

        // 5. Background Keep-Alive (HyperOS Clear-All Shield)
        keepAliveSwitch = createSwitch(prefs.keepAliveEnabled) { checked ->
            prefs.setKeepAliveEnabled(checked)
        }
        card.addView(
            createToggleRow(
                title = "Background Keep-Alive (HyperOS Clear-All Shield)",
                subtitle = "Silent minimal foreground shield survives Clear All (zero polling, hideable in notification settings)",
                toggle = keepAliveSwitch
            )
        )
        card.addView(createDivider())

        // 6. Hardware Keyboard Only (Battery Saver)
        keyboardOnlySwitch = createSwitch(prefs.keyboardOnlyMode) { checked ->
            prefs.setKeyboardOnlyMode(checked)
            uiHandler.post { refreshStatusIndicators() }
        }
        card.addView(
            createToggleRow(
                title = "Hardware Keyboard Only (Battery Saver)",
                subtitle = "Deep sleep (0% CPU, Shizuku off & caches cleared) until keyboard connects",
                toggle = keyboardOnlySwitch
            )
        )
        card.addView(createDivider())

        // 7. Max Apps
        card.addView(
            settingBlockTitle(
                "Max Apps in HUD",
                "Maximum number of recent apps displayed in the paged strip"
            )
        )
        card.addView(buildMaxAppsSelector())

        return card
    }

    private fun buildTriggerSelector(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        triggerOptionViews.clear()
        TriggerKey.entries.forEachIndexed { idx, key ->
            val pill = createSegmentPill(key.label) {
                prefs.setTriggerKey(key)
                updateTriggerSelection()
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx < TriggerKey.entries.lastIndex) marginEnd = dp(8)
            }
            pill.layoutParams = lp
            triggerOptionViews[key] = pill
            row.addView(pill)
        }
        updateTriggerSelection()
        return row
    }

    private fun buildMaxAppsSelector(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        maxAppsOptionViews.clear()
        SnapSwitchPrefs.MAX_APPS_OPTIONS.forEachIndexed { idx, count ->
            val label = if (count >= 40) "All ($count)" else "$count"
            val pill = createSegmentPill(label) {
                prefs.setMaxApps(count)
                updateMaxAppsSelection()
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx < SnapSwitchPrefs.MAX_APPS_OPTIONS.lastIndex) marginEnd = dp(8)
            }
            pill.layoutParams = lp
            maxAppsOptionViews[count] = pill
            row.addView(pill)
        }
        updateMaxAppsSelection()
        return row
    }

    private fun buildPreviewButton(): View {
        return TextView(this).apply {
            text = "Preview Overlay Now"
            gravity = Gravity.CENTER
            setTextColor(COLOR_BG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(20), dp(14), dp(20), dp(14))
            minHeight = dp(48)
            background = withRipple(
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.WHITE)
                },
                rippleColor = 0x260E1014
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(20)
            }
            setOnClickListener {
                val svc = SnapSwitchAccessibilityService.instance
                if (svc != null) {
                    svc.triggerPreviewOverlay()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "Enable SnapSwitch Accessibility Service first",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun refreshStatusIndicators() {
        if (isFinishing || isDestroyed || !::a11yStatusBadge.isInitialized) return
        val svc = SnapSwitchAccessibilityService.instance
        val detectedKb = HardwareKeyboardDetector.findConnectedKeyboardName(this)
        val runtime = HardwareKeyboardDetector.resolveRuntimeStatus(
            serviceRunning = svc != null,
            hasKeyFilter = svc?.hasKeyFilterCapability == true,
            keyboardOnlyMode = prefs.keyboardOnlyMode,
            isActiveForKeyboard = svc?.isActiveForKeyboard == true,
            keyboardName = detectedKb ?: svc?.connectedKeyboardName
        )
        val sleepingForNoKb = runtime.engineState == HardwareKeyboardDetector.EngineState.STANDBY

        if (::keyboardStatusBadge.isInitialized) {
            styleStatusBadge(
                keyboardStatusBadge,
                runtime.keyboardBadge,
                if (runtime.keyboardConnected) BadgeTone.OK else BadgeTone.WARN
            )
            keyboardSubtitleView.text = runtime.keyboardDetail
        }

        if (::engineStatusBadge.isInitialized) {
            val engineTone = when (runtime.engineState) {
                HardwareKeyboardDetector.EngineState.ACTIVE -> BadgeTone.OK
                HardwareKeyboardDetector.EngineState.STANDBY -> BadgeTone.STANDBY
                HardwareKeyboardDetector.EngineState.STOPPED -> BadgeTone.WARN
            }
            styleStatusBadge(engineStatusBadge, runtime.engineBadge, engineTone)
            engineSubtitleView.text = runtime.engineDetail
        }

        when {
            svc == null -> {
                styleStatusBadge(a11yStatusBadge, text = "DISABLED", ok = false)
            }

            !svc.hasKeyFilterCapability -> {
                styleStatusBadge(a11yStatusBadge, text = "RE-ENABLE A11Y", ok = false)
            }

            sleepingForNoKb -> {
                styleStatusBadge(a11yStatusBadge, text = "STANDBY • NO KB", tone = BadgeTone.STANDBY)
            }

            else -> {
                styleStatusBadge(a11yStatusBadge, text = "ACTIVE • KEYS OK", ok = true)
            }
        }

        val hasSecureSettings = AccessibilityHealer.hasWriteSecureSettings(this)
        val shizukuPerm = ShizukuBridge.hasPermission()
        val a11yBroken = svc == null || !svc.hasKeyFilterCapability
        if (::a11ySubtitleView.isInitialized) {
            a11ySubtitleView.text = when {
                hasSecureSettings ->
                    "Captures Alt+Tab & HUD • Auto-heal & reboot persistence ON"
                shizukuPerm ->
                    "Tap Auto-Enable to grant via Shizuku (survives reboots)"
                else ->
                    "Captures hardware Alt+Tab & displays HUD"
            }
        }
        if (::a11yActionBtn.isInitialized && !isA11yActionBusy) {
            a11yActionBtn.text = when {
                a11yBroken && (hasSecureSettings || shizukuPerm) ->
                    if (AccessibilityHealer.isListedInSecureSettings(this)) "Auto-Fix" else "Auto-Enable"
                !a11yBroken && !hasSecureSettings && shizukuPerm -> "Harden"
                else -> "Accessibility"
            }
        }

        when (ShizukuBridge.getStatus()) {
            ShizukuBridge.Status.CONNECTED -> {
                styleStatusBadge(shizukuStatusBadge, "CONNECTED", ok = true)
                shizukuActionBtn.text = "Ready"
            }

            ShizukuBridge.Status.BINDING -> {
                if (sleepingForNoKb) {
                    styleStatusBadge(shizukuStatusBadge, "SLEEPING (NO KB)", tone = BadgeTone.STANDBY)
                    shizukuActionBtn.text = "Standby"
                } else {
                    styleStatusBadge(shizukuStatusBadge, "BINDING", ok = true)
                    shizukuActionBtn.text = "Reconnect"
                }
            }

            ShizukuBridge.Status.PERMISSION_REQUIRED -> {
                styleStatusBadge(shizukuStatusBadge, "GRANT NEEDED", ok = false)
                shizukuActionBtn.text = "Authorize"
            }

            ShizukuBridge.Status.NOT_RUNNING -> {
                styleStatusBadge(shizukuStatusBadge, "NOT RUNNING", ok = false)
                shizukuActionBtn.text = "Open Shizuku"
            }
        }

        if (::keyMonitorText.isInitialized) {
            if (sleepingForNoKb) {
                keyMonitorText.text = STANDBY_MONITOR_TEXT
            } else if (keyMonitorText.text == STANDBY_MONITOR_TEXT) {
                keyMonitorText.text = svc?.let { "${it.lastPerfSummary}\nKey: ${it.lastKeySummary}" }
                    ?: "Key Monitor: waiting for hardware key..."
            }
        }

        if (::updateSubtitleView.isInitialized && !isUpdateBusy) {
            val readyApk = downloadedApkFile
            if (readyApk != null && readyApk.isFile && packageManager.canRequestPackageInstalls()) {
                updateSubtitleView.text = "Ready to install ${availableRelease?.tagName.orEmpty()} — tap Install".trim()
                updateActionBtn.text = "Install"
            }
        }
    }

    private fun syncControlsFromPrefs() {
        zeroAnimSwitch.isChecked = prefs.zeroAnimSwitch
        thumbnailsSwitch.isChecked = prefs.thumbnailsEnabled
        keepAliveSwitch.isChecked = prefs.keepAliveEnabled
        keyboardOnlySwitch.isChecked = prefs.keyboardOnlyMode
        updateTriggerSelection()
        updateMaxAppsSelection()
    }

    private fun updateTriggerSelection() {
        val selected = prefs.triggerKey
        for ((key, view) in triggerOptionViews) {
            styleSegmentPill(view, key == selected)
        }
    }

    private fun updateMaxAppsSelection() {
        val selected = prefs.maxApps
        for ((value, view) in maxAppsOptionViews) {
            styleSegmentPill(view, value == selected)
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not open Accessibility Settings", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleAccessibilityAction() {
        if (isA11yActionBusy) return
        val svc = SnapSwitchAccessibilityService.instance
        val a11yBroken = svc == null || !svc.hasKeyFilterCapability
        val hasSecureSettings = AccessibilityHealer.hasWriteSecureSettings(this)
        val shizukuPerm = ShizukuBridge.hasPermission()

        when {
            a11yBroken && shizukuPerm -> {
                runShizukuAccessibilityFix(enableOrRestart = true, showSuccessToast = true)
            }
            a11yBroken && hasSecureSettings -> {
                isA11yActionBusy = true
                if (::a11yActionBtn.isInitialized) a11yActionBtn.text = "Fixing..."
                val appCtx = applicationContext
                Thread({
                    val ok = AccessibilityHealer.enableOrRestartViaSecureSettings(
                        context = appCtx,
                        forceRestart = true,
                        bypassCooldown = true
                    )
                    uiHandler.postDelayed({
                        isA11yActionBusy = false
                        if (isFinishing || isDestroyed) return@postDelayed
                        refreshStatusIndicators()
                        if (ok) {
                            Toast.makeText(this, "Accessibility enabled & protected", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this, "Auto-fix failed — opening Accessibility Settings", Toast.LENGTH_SHORT).show()
                            openAccessibilitySettings()
                        }
                    }, 450L)
                }, "SnapSwitch-A11yFix").apply { isDaemon = true }.start()
            }
            !a11yBroken && !hasSecureSettings && shizukuPerm -> {
                runShizukuAccessibilityFix(enableOrRestart = false, showSuccessToast = true)
            }
            else -> openAccessibilitySettings()
        }
    }

    private fun runShizukuAccessibilityFix(enableOrRestart: Boolean, showSuccessToast: Boolean) {
        if (isA11yActionBusy) return
        isA11yActionBusy = true
        if (::a11yActionBtn.isInitialized) {
            a11yActionBtn.text = if (enableOrRestart) "Fixing..." else "Hardening..."
        }
        val appCtx = applicationContext
        val pkg = appCtx.packageName
        val comp = AccessibilityHealer.canonicalComponentName(pkg)
        ShizukuBridge.ensureAccessibilityAndPersistenceAsync(
            packageName = pkg,
            serviceComponent = comp,
            enableOrRestart = enableOrRestart
        ) { shizukuOk ->
            val fallbackOk = !shizukuOk && enableOrRestart && AccessibilityHealer.hasWriteSecureSettings(appCtx)
            if (fallbackOk) {
                Thread({
                    val healed = AccessibilityHealer.enableOrRestartViaSecureSettings(
                        context = appCtx,
                        forceRestart = true,
                        bypassCooldown = true
                    )
                    finishA11yFixUi(healed, enableOrRestart, showSuccessToast)
                }, "SnapSwitch-A11yFallback").apply { isDaemon = true }.start()
            } else {
                finishA11yFixUi(shizukuOk, enableOrRestart, showSuccessToast)
            }
        }
    }

    private fun finishA11yFixUi(ok: Boolean, enableOrRestart: Boolean, showSuccessToast: Boolean) {
        val delayMs = if (enableOrRestart) 450L else 100L
        uiHandler.postDelayed({
            isA11yActionBusy = false
            if (isFinishing || isDestroyed) return@postDelayed
            refreshStatusIndicators()
            if (ok) {
                if (showSuccessToast) {
                    val msg = if (enableOrRestart) {
                        "Accessibility enabled & protected"
                    } else {
                        "Reboot persistence & auto-heal enabled"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            } else if (enableOrRestart) {
                Toast.makeText(this, "Auto-fix failed — opening Accessibility Settings", Toast.LENGTH_SHORT).show()
                openAccessibilitySettings()
            } else if (showSuccessToast) {
                Toast.makeText(this, "Hardening via Shizuku failed", Toast.LENGTH_SHORT).show()
            }
        }, delayMs)
    }

    private fun handleShizukuAction() {
        if (ShizukuBridge.isShizukuRunning()) {
            if (!ShizukuBridge.hasPermission()) {
                autoShizukuGrantTriggered = false
                ShizukuBridge.requestPermission()
            } else {
                val svc = SnapSwitchAccessibilityService.instance
                if (svc != null) {
                    svc.ensureShizukuBound()
                    if (!AccessibilityHealer.hasWriteSecureSettings(this)) {
                        runShizukuAccessibilityFix(enableOrRestart = false, showSuccessToast = true)
                    } else {
                        Toast.makeText(this, "Shizuku daemon service connected", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    runShizukuAccessibilityFix(enableOrRestart = true, showSuccessToast = true)
                }
            }
        } else {
            val shizukuLaunch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
            if (shizukuLaunch != null) {
                startActivity(shizukuLaunch)
            } else {
                Toast.makeText(this, "Install and start Shizuku first", Toast.LENGTH_SHORT).show()
            }
        }
        refreshStatusIndicators()
    }

    private fun handleUpdateAction() {
        if (isUpdateBusy) return

        val readyApk = downloadedApkFile
        if (readyApk != null && readyApk.isFile) {
            launchApkInstaller(readyApk)
            return
        }

        val pendingRelease = availableRelease
        if (pendingRelease != null) {
            startUpdateDownload(pendingRelease)
            return
        }

        isUpdateBusy = true
        updateActionBtn.text = "Checking..."
        styleStatusBadge(updateStatusBadge, "CHECKING", ok = true)
        updateSubtitleView.text = "Querying GitHub Releases..."

        Thread {
            val result = AppUpdater.fetchLatestRelease()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                isUpdateBusy = false
                result.onSuccess { release ->
                    if (AppUpdater.isNewerVersion(release.versionName, BuildConfig.VERSION_NAME)) {
                        availableRelease = release
                        val kb = (release.sizeBytes / 1024L).coerceAtLeast(1L)
                        styleStatusBadge(updateStatusBadge, "${release.tagName} NEW", ok = false)
                        updateSubtitleView.text = "${release.assetName} ($kb KB) — tap Update to install"
                        updateActionBtn.text = "Update"
                    } else {
                        availableRelease = null
                        styleStatusBadge(updateStatusBadge, "UP TO DATE", ok = true)
                        updateSubtitleView.text = "Already on latest (${release.tagName})"
                        updateActionBtn.text = "Check"
                    }
                }.onFailure { err ->
                    styleStatusBadge(updateStatusBadge, "CHECK FAILED", ok = false)
                    updateSubtitleView.text = err.message ?: "Could not reach GitHub Releases"
                    updateActionBtn.text = "Retry"
                }
            }
        }.apply {
            isDaemon = true
            name = "SnapSwitch-UpdateCheck"
            start()
        }
    }

    private fun startUpdateDownload(release: AppUpdater.ReleaseInfo) {
        isUpdateBusy = true
        updateActionBtn.text = "0%"
        styleStatusBadge(updateStatusBadge, "DOWNLOADING", ok = true)
        updateSubtitleView.text = "Downloading ${release.assetName}..."

        val appCtx = applicationContext
        Thread {
            val result = AppUpdater.downloadApk(appCtx, release) { pct ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && isUpdateBusy) {
                        updateActionBtn.text = "$pct%"
                    }
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                isUpdateBusy = false
                result.onSuccess { apkFile ->
                    downloadedApkFile = apkFile
                    styleStatusBadge(updateStatusBadge, "READY", ok = true)
                    updateSubtitleView.text = "Downloaded ${release.tagName} — tap Install"
                    updateActionBtn.text = "Install"
                    launchApkInstaller(apkFile)
                }.onFailure { err ->
                    styleStatusBadge(updateStatusBadge, "FAILED", ok = false)
                    updateSubtitleView.text = err.message ?: "Download failed"
                    updateActionBtn.text = "Retry"
                }
            }
        }.apply {
            isDaemon = true
            name = "SnapSwitch-UpdateDL"
            start()
        }
    }

    private fun launchApkInstaller(apkFile: File) {
        try {
            if (!packageManager.canRequestPackageInstalls()) {
                Toast.makeText(
                    this,
                    "Allow SnapSwitch to install updates, then tap Install",
                    Toast.LENGTH_LONG
                ).show()
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
                startActivity(settingsIntent)
                return
            }
            startActivity(AppUpdater.buildInstallIntent(this, apkFile))
        } catch (t: Throwable) {
            Toast.makeText(this, "Could not launch installer: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openAppInfoSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not open App Info", Toast.LENGTH_SHORT).show()
        }
    }

    // -------------------------------------------------------------------------
    // Minimal View Helpers
    // -------------------------------------------------------------------------

    private fun sectionLabel(title: String): TextView {
        return TextView(this).apply {
            text = title
            setTextColor(COLOR_TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(16)
                bottomMargin = dp(8)
                marginStart = dp(4)
            }
        }
    }

    private fun createCardContainer(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(COLOR_CARD_BG)
                setStroke(dp(1), COLOR_CARD_BORDER)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun createDivider(): View {
        return View(this).apply {
            setBackgroundColor(COLOR_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply {
                topMargin = dp(14)
                bottomMargin = dp(14)
            }
        }
    }

    private fun createActionRow(
        title: String,
        subtitle: String,
        badge: TextView?,
        buttonText: String,
        onClick: () -> Unit
    ): View = createActionRowWithButtonRef(title, subtitle, badge, buttonText, onClick).first

    private fun createActionRowWithButtonRef(
        title: String,
        subtitle: String,
        badge: TextView?,
        buttonText: String,
        onClick: () -> Unit
    ): Pair<View, TextView> {
        val (row, btn, _) = createActionRowWithRefs(title, subtitle, badge, buttonText, onClick)
        return row to btn
    }

    private fun createActionRowWithRefs(
        title: String,
        subtitle: String,
        badge: TextView?,
        buttonText: String,
        onClick: () -> Unit
    ): Triple<View, TextView, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        titleRow.addView(
            TextView(this).apply {
                text = title
                setTextColor(COLOR_TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
        )
        if (badge != null) {
            titleRow.addView(badge)
        }
        textCol.addView(titleRow)

        val subtitleView = TextView(this).apply {
            text = subtitle
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3) }
        }
        textCol.addView(subtitleView)

        val btn = TextView(this).apply {
            text = buttonText
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            minHeight = dp(44)
            background = withRipple(
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10).toFloat()
                    setColor(COLOR_BUTTON_BG)
                    setStroke(dp(1), COLOR_CARD_BORDER)
                }
            )
            setOnClickListener { onClick() }
        }

        row.addView(textCol)
        row.addView(btn)
        return Triple(row, btn, subtitleView)
    }

    private fun createStatusInfoRow(
        title: String,
        subtitle: String,
        badge: TextView
    ): Pair<View, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        titleRow.addView(
            TextView(this).apply {
                text = title
                setTextColor(COLOR_TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
        )
        titleRow.addView(badge)
        textCol.addView(titleRow)

        val subtitleView = TextView(this).apply {
            text = subtitle
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3) }
        }
        textCol.addView(subtitleView)

        row.addView(textCol)
        return row to subtitleView
    }

    private fun createToggleRow(title: String, subtitle: String, toggle: Switch): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { toggle.isChecked = !toggle.isChecked }
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
        }
        textCol.addView(
            TextView(this).apply {
                text = title
                setTextColor(COLOR_TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
        )
        textCol.addView(
            TextView(this).apply {
                text = subtitle
                setTextColor(COLOR_TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(3) }
            }
        )

        row.addView(textCol)
        row.addView(toggle)
        return row
    }

    private fun settingBlockTitle(title: String, subtitle: String): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                TextView(this@MainActivity).apply {
                    text = title
                    setTextColor(COLOR_TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                }
            )
            addView(
                TextView(this@MainActivity).apply {
                    text = subtitle
                    setTextColor(COLOR_TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(2) }
                }
            )
        }
    }

    private fun createSwitch(initial: Boolean, onChange: (Boolean) -> Unit): Switch {
        return Switch(this).apply {
            isChecked = initial
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }
    }

    private fun createStatusBadge(): TextView {
        return TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        }
    }

    private enum class BadgeTone { OK, STANDBY, WARN }

    private fun styleStatusBadge(badge: TextView, text: String, ok: Boolean) {
        styleStatusBadge(badge, text, if (ok) BadgeTone.OK else BadgeTone.WARN)
    }

    private fun styleStatusBadge(badge: TextView, text: String, tone: BadgeTone) {
        val textColor = when (tone) {
            BadgeTone.OK -> COLOR_OK_TEXT
            BadgeTone.STANDBY -> COLOR_STANDBY_TEXT
            BadgeTone.WARN -> COLOR_WARN_TEXT
        }
        val bgColor = when (tone) {
            BadgeTone.OK -> COLOR_OK_BG
            BadgeTone.STANDBY -> COLOR_STANDBY_BG
            BadgeTone.WARN -> COLOR_WARN_BG
        }
        badge.text = text
        badge.setTextColor(textColor)
        val existing = badge.background as? GradientDrawable
        if (existing != null) {
            existing.setColor(bgColor)
        } else {
            badge.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6).toFloat()
                setColor(bgColor)
            }
        }
    }

    private fun createSegmentPill(label: String, onClick: () -> Unit): TextView {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(COLOR_BUTTON_BG)
            setStroke(dp(1), COLOR_CARD_BORDER)
        }
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            minHeight = dp(44)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = withRipple(bg)
            setOnClickListener { onClick() }
        }
    }

    private fun styleSegmentPill(view: TextView, selected: Boolean) {
        view.setTextColor(if (selected) COLOR_BG else COLOR_TEXT_SECONDARY)
        val ripple = view.background as? RippleDrawable
        val content = (ripple?.getDrawable(0) as? GradientDrawable)
            ?: (view.background as? GradientDrawable)
        if (content != null) {
            content.setColor(if (selected) Color.WHITE else COLOR_BUTTON_BG)
            content.setStroke(if (selected) 0 else dp(1), COLOR_CARD_BORDER)
            ripple?.setColor(ColorStateList.valueOf(if (selected) 0x260E1014 else 0x33FFFFFF))
        } else {
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(if (selected) Color.WHITE else COLOR_BUTTON_BG)
                if (!selected) setStroke(dp(1), COLOR_CARD_BORDER)
            }
            view.background = withRipple(bg, if (selected) 0x260E1014 else 0x33FFFFFF)
        }
    }

    private fun withRipple(content: GradientDrawable, rippleColor: Int = 0x33FFFFFF): RippleDrawable {
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, content)
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    companion object {
        private const val COLOR_BG = 0xFF0E1014.toInt()
        private const val COLOR_CARD_BG = 0xFF171A21.toInt()
        private const val COLOR_CARD_BORDER = 0x26FFFFFF
        private const val COLOR_DIVIDER = 0x16FFFFFF
        private const val COLOR_BUTTON_BG = 0xFF222630.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xF5FFFFFF.toInt()
        private const val COLOR_TEXT_SECONDARY = 0x99FFFFFF.toInt()
        private const val COLOR_TEXT_MUTED = 0x66FFFFFF
        private const val COLOR_OK_BG = 0x2A34D399
        private const val COLOR_OK_TEXT = 0xFF34D399.toInt()
        private const val COLOR_STANDBY_BG = 0x2A60A5FA
        private const val COLOR_STANDBY_TEXT = 0xFF93C5FD.toInt()
        private const val COLOR_WARN_BG = 0x2AFBBF24
        private const val COLOR_WARN_TEXT = 0xFFFBBF24.toInt()
        private const val STANDBY_MONITOR_TEXT =
            "Standby mode: connect a hardware keyboard to activate SnapSwitch"
    }
}
