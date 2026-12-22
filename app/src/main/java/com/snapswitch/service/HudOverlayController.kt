package com.snapswitch.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.snapswitch.RecentTaskInfo
import com.snapswitch.core.ThumbnailCache
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Glassmorphic live-preview Alt+Tab HUD overlay.
 *
 * Performance design:
 * - Pre-inflated ONCE on service startup with a fixed pool of 10 reusable card views.
 * - Zero view inflation and zero animations on show/hide/selection changes (0ms snap).
 * - Toggles View.VISIBLE / View.GONE with FLAG_NOT_TOUCHABLE when hidden.
 * - Uses API 31+ FLAG_BLUR_BEHIND / blurBehindRadius when supported by the compositor.
 */
class HudOverlayController(
    private val context: Context,
    private val metadataCache: AppMetadataCache,
    private val thumbnailCache: ThumbnailCache,
    private val onCardClicked: (Int) -> Unit,
    private val onOutsideTapped: () -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density

    private val rootContainer: FrameLayout
    private val scrollView: HorizontalScrollView
    private val stripLayout: LinearLayout
    private val emptyStateText: TextView
    private val cardSlots: Array<CardSlot>

    private val layoutParams: WindowManager.LayoutParams
    private var attached: Boolean = false
    private var visible: Boolean = false
    private var activeCount: Int = 0
    private var currentSelectedIndex: Int = -1
    private var currentCardWidthPx: Int = dp(176)

    private class CardSlot(
        val root: LinearLayout,
        val thumbContainer: FrameLayout,
        val thumbView: ImageView,
        val fallbackIconView: ImageView,
        val smallIconView: ImageView,
        val labelView: TextView,
        val selectedBg: GradientDrawable,
        val normalBg: GradientDrawable
    )

    init {
        val cornerRadiusPx = dp(20).toFloat()
        val panelBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(COLOR_GLASS_BG)
            setStroke(dp(1), COLOR_GLASS_BORDER)
        }

        rootContainer = object : FrameLayout(context) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.action == MotionEvent.ACTION_OUTSIDE) {
                    onOutsideTapped()
                    return true
                }
                return super.onTouchEvent(event)
            }
        }.apply {
            background = panelBg
            elevation = dp(16).toFloat()
            val padH = dp(14)
            val padV = dp(14)
            setPadding(padH, padV, padH, padV)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            visibility = View.GONE
        }

        scrollView = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        stripLayout = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        cardSlots = Array(MAX_SLOTS) { index ->
            createCardSlot(index).also { slot ->
                slot.root.visibility = View.GONE
                stripLayout.addView(slot.root)
            }
        }

        scrollView.addView(stripLayout)
        rootContainer.addView(scrollView)

        emptyStateText = TextView(context).apply {
            text = "No recent apps yet"
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(24), dp(18), dp(24), dp(18))
            visibility = View.GONE
        }
        rootContainer.addView(emptyStateText)

        layoutParams = WindowManager.LayoutParams(
            0,
            0,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            FLAGS_HIDDEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            windowAnimations = 0
            title = "SnapSwitchHUD"
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    fun attach() {
        if (attached) return
        try {
            windowManager.addView(rootContainer, layoutParams)
            attached = true
        } catch (_: Throwable) {
            attached = false
        }
    }

    fun detach() {
        if (!attached) return
        try {
            windowManager.removeViewImmediate(rootContainer)
        } catch (_: Throwable) {
        }
        attached = false
        visible = false
    }

    fun isVisible(): Boolean = visible

    fun show(
        tasks: List<RecentTaskInfo>,
        selectedIndex: Int,
        thumbnailsEnabled: Boolean
    ) {
        if (!attached) attach()
        if (!attached) return

        val displayBounds = windowManager.currentWindowMetrics.bounds
        val screenW = displayBounds.width().coerceAtLeast(dp(320))
        val screenH = displayBounds.height().coerceAtLeast(dp(320))
        val isLandscape = screenW >= screenH

        val count = min(tasks.size, MAX_SLOTS)
        activeCount = count

        val maxPanelWidth = min((screenW * 0.92f).roundToInt(), dp(1200))
        val gapPx = dp(10)
        val panelHorizontalPadding = dp(28)

        // Responsive card width tailored for tablets (landscape & portrait)
        val targetCardWidth = if (isLandscape) dp(184) else dp(152)
        val fitWidth = if (count in 1..6) {
            val available = maxPanelWidth - panelHorizontalPadding - gapPx * (count - 1)
            min(targetCardWidth, (available / count).coerceAtLeast(dp(120)))
        } else {
            targetCardWidth
        }
        currentCardWidthPx = fitWidth
        val thumbW = fitWidth - dp(16)
        val thumbH = (thumbW * 10) / 16

        if (count == 0) {
            scrollView.visibility = View.GONE
            emptyStateText.visibility = View.VISIBLE
            for (slot in cardSlots) {
                slot.root.visibility = View.GONE
            }
        } else {
            emptyStateText.visibility = View.GONE
            scrollView.visibility = View.VISIBLE

            for (i in 0 until MAX_SLOTS) {
                val slot = cardSlots[i]
                if (i >= count) {
                    slot.root.visibility = View.GONE
                    continue
                }

                val task = tasks[i]
                val meta = metadataCache.get(task.packageName)
                val thumb: Bitmap? = if (thumbnailsEnabled) thumbnailCache.get(task.packageName) else null

                val lp = slot.root.layoutParams as LinearLayout.LayoutParams
                lp.width = fitWidth
                lp.marginEnd = if (i == count - 1) 0 else gapPx
                slot.root.layoutParams = lp

                val thumbLp = slot.thumbContainer.layoutParams as LinearLayout.LayoutParams
                thumbLp.width = ViewGroup.LayoutParams.MATCH_PARENT
                thumbLp.height = thumbH
                slot.thumbContainer.layoutParams = thumbLp

                if (thumb != null && !thumb.isRecycled) {
                    slot.thumbView.setImageBitmap(thumb)
                    slot.thumbView.visibility = View.VISIBLE
                    slot.fallbackIconView.visibility = View.GONE
                } else {
                    slot.thumbView.setImageDrawable(null)
                    slot.thumbView.visibility = View.GONE
                    slot.fallbackIconView.setImageDrawable(meta.icon)
                    slot.fallbackIconView.visibility = View.VISIBLE
                }

                slot.smallIconView.setImageDrawable(meta.icon)
                slot.labelView.text = meta.label
                slot.root.visibility = View.VISIBLE
            }
        }

        val desiredPanelWidth = if (count == 0) {
            ViewGroup.LayoutParams.WRAP_CONTENT
        } else {
            val totalStrip = count * fitWidth + (count - 1) * gapPx + panelHorizontalPadding
            if (totalStrip > maxPanelWidth) maxPanelWidth else ViewGroup.LayoutParams.WRAP_CONTENT
        }

        layoutParams.width = desiredPanelWidth
        layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
        layoutParams.flags = buildVisibleFlags()
        applyBlurRadius(enabled = true)

        rootContainer.visibility = View.VISIBLE
        visible = true

        try {
            windowManager.updateViewLayout(rootContainer, layoutParams)
        } catch (_: Throwable) {
        }

        updateSelection(selectedIndex)
    }

    fun updateSelection(selectedIndex: Int) {
        currentSelectedIndex = selectedIndex
        if (!visible || activeCount <= 0) return

        for (i in 0 until activeCount) {
            val slot = cardSlots[i]
            val isSelected = i == selectedIndex
            slot.root.background = if (isSelected) slot.selectedBg else slot.normalBg
            slot.labelView.setTextColor(if (isSelected) COLOR_TEXT_PRIMARY else COLOR_TEXT_SECONDARY)
        }

        // Instant 0ms scroll to keep selected card centered in view
        if (selectedIndex in 0 until activeCount) {
            val targetView = cardSlots[selectedIndex].root
            scrollView.post {
                val svWidth = scrollView.width
                if (svWidth > 0) {
                    val targetCenter = targetView.left + targetView.width / 2
                    val scrollX = (targetCenter - svWidth / 2).coerceAtLeast(0)
                    scrollView.scrollTo(scrollX, 0)
                }
            }
        }
    }

    fun hide() {
        if (!attached) return
        visible = false
        currentSelectedIndex = -1
        rootContainer.visibility = View.GONE
        layoutParams.width = 0
        layoutParams.height = 0
        layoutParams.flags = FLAGS_HIDDEN
        applyBlurRadius(enabled = false)
        try {
            windowManager.updateViewLayout(rootContainer, layoutParams)
        } catch (_: Throwable) {
        }
    }

    private fun buildVisibleFlags(): Int {
        var flags = FLAGS_VISIBLE_BASE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                if (windowManager.isCrossWindowBlurEnabled) {
                    flags = flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                }
            } catch (_: Throwable) {
            }
        }
        return flags
    }

    private fun applyBlurRadius(enabled: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                layoutParams.blurBehindRadius =
                    if (enabled && windowManager.isCrossWindowBlurEnabled) dp(28) else 0
            } catch (_: Throwable) {
            }
        }
    }

    private fun createCardSlot(index: Int): CardSlot {
        val cardRadiusPx = dp(14).toFloat()
        val thumbRadiusPx = dp(9).toFloat()

        val selectedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cardRadiusPx
            setColor(COLOR_CARD_SELECTED_BG)
            setStroke(dp(2), COLOR_CARD_SELECTED_BORDER)
        }

        val normalBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cardRadiusPx
            setColor(COLOR_CARD_NORMAL_BG)
            setStroke(dp(1), COLOR_CARD_NORMAL_BORDER)
        }

        val cardRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(8)
            setPadding(pad, pad, pad, pad)
            background = normalBg
            isClickable = true
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(currentCardWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnClickListener { onCardClicked(index) }
        }

        val thumbBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = thumbRadiusPx
            setColor(COLOR_THUMB_PLACEHOLDER)
        }

        val thumbContainer = FrameLayout(context).apply {
            background = thumbBg
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, thumbRadiusPx)
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(100)
            )
        }

        val thumbView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
        }

        val fallbackIconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            val size = dp(44)
            layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
        }

        thumbContainer.addView(thumbView)
        thumbContainer.addView(fallbackIconView)
        cardRoot.addView(thumbContainer)

        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
        }

        val smallIconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            val size = dp(20)
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = dp(7)
            }
        }

        val labelView = TextView(context).apply {
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        footer.addView(smallIconView)
        footer.addView(labelView)
        cardRoot.addView(footer)

        return CardSlot(
            root = cardRoot,
            thumbContainer = thumbContainer,
            thumbView = thumbView,
            fallbackIconView = fallbackIconView,
            smallIconView = smallIconView,
            labelView = labelView,
            selectedBg = selectedBg,
            normalBg = normalBg
        )
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    companion object {
        const val MAX_SLOTS = 20

        private const val COLOR_GLASS_BG = 0xD914161A.toInt()
        private const val COLOR_GLASS_BORDER = 0x2AFFFFFF
        private const val COLOR_CARD_SELECTED_BG = 0x24FFFFFF
        private const val COLOR_CARD_SELECTED_BORDER = Color.WHITE
        private const val COLOR_CARD_NORMAL_BG = 0x661C1F26
        private const val COLOR_CARD_NORMAL_BORDER = 0x1AFFFFFF
        private const val COLOR_THUMB_PLACEHOLDER = 0xFF1C1F26.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xF5FFFFFF.toInt()
        private const val COLOR_TEXT_SECONDARY = 0xB8FFFFFF.toInt()

        private const val FLAGS_HIDDEN =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        private const val FLAGS_VISIBLE_BASE =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
    }
}
