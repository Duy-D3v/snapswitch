package com.snapswitch.service

import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.snapswitch.RecentTaskInfo
import com.snapswitch.core.HudPaginator
import com.snapswitch.core.ThumbnailCache
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Glassmorphic paged live-preview Alt+Tab HUD overlay.
 *
 * Performance & UX design:
 * - Pre-inflates 12 reusable card slots at startup and lazily grows up to 40 if needed.
 * - Zero scroll/highlight animation when cycling within the same page (0ms snap).
 * - Crisp 130ms PathInterpolator(0.2f, 0f, 0f, 1f) page slide only when crossing page boundaries,
 *   cancelling prior animators for rapid-tap safety.
 * - Supports async TaskSnapshot hot-updates with a subtle 60ms fade-in only when replacing a placeholder.
 * - Toggles View.VISIBLE / View.GONE with FLAG_NOT_TOUCHABLE when hidden and API 31+ blur behind.
 */
@SuppressLint("ClickableViewAccessibility")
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
    private val panelColumn: LinearLayout
    private val topBar: LinearLayout
    private val pageBadgeView: TextView
    private val middleRow: LinearLayout
    private val leftChevron: TextView
    private val rightChevron: TextView
    private val scrollView: HorizontalScrollView
    private val stripLayout: LinearLayout
    private val dotsRow: LinearLayout
    private val emptyStateText: TextView

    private val pageSlots = ArrayList<PageSlot>(4)
    private val cardSlots = ArrayList<CardSlot>(INITIAL_SLOTS)
    private val dotViews = ArrayList<View>(8)
    private val pageInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)

    private val layoutParams: WindowManager.LayoutParams
    private var attached: Boolean = false
    private var visible: Boolean = false
    private var activeCount: Int = 0
    private var currentSelectedIndex: Int = -1
    private var currentCardWidthPx: Int = dp(192)
    private var currentColumnsPerRow: Int = 6
    private var currentRowsPerPage: Int = 1
    private var currentCardsPerPage: Int = 12
    private var currentTotalPages: Int = 0
    private var currentPage: Int = 0
    private var currentPageStridePx: Int = 0
    private var currentThumbEnabled: Boolean = true
    private var pageScrollAnimator: ObjectAnimator? = null
    private var touchDownX: Float = 0f
    private var hoverArmed: Boolean = false
    private var lastHoverRawX: Float = Float.NaN
    private var lastHoverRawY: Float = Float.NaN
    private val hoverMoveSlopPx: Float = dp(4).toFloat()
    private var lastLayoutKey: String = ""
    private var lastBoundPackages: List<String> = emptyList()
    private var lastRenderedPage: Int = -1
    private var lastRenderedBadgeIdx: Int = -1
    private var lastRenderedBadgeCount: Int = -1

    var onPageNavigated: ((Int) -> Unit)? = null
    var onCardHovered: ((Int) -> Unit)? = null
    var onCardCloseClicked: ((Int) -> Unit)? = null
    var onWheelScroll: ((Int) -> Unit)? = null

    private class PageSlot(
        val root: LinearLayout,
        val row1: LinearLayout,
        val row2: LinearLayout
    )

    private class CardSlot(
        val root: LinearLayout,
        val thumbContainer: FrameLayout,
        val thumbView: ImageView,
        val fallbackIconView: ImageView,
        val closeBtn: TextView,
        val closeNormalBg: GradientDrawable,
        val closeHoverBg: GradientDrawable,
        val footer: LinearLayout,
        val smallIconView: ImageView,
        val labelView: TextView,
        val selectedBg: GradientDrawable,
        val normalBg: GradientDrawable,
        val placeholderBg: GradientDrawable,
        var boundPackageName: String? = null,
        var boundIndex: Int = -1,
        var boundBitmap: Bitmap? = null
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
            val padV = dp(12)
            setPadding(padH, padV, padH, padV)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            visibility = View.GONE
            setOnHoverListener { _, event -> handlePointerHover(event, cardIndex = -1) }
            setOnGenericMotionListener { _, event -> handleWheelMotion(event) }
        }

        panelColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
            visibility = View.GONE
            setOnHoverListener { _, event -> handlePointerHover(event, cardIndex = -1) }
        }

        pageBadgeView = TextView(context).apply {
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(99).toFloat()
                setColor(COLOR_BADGE_BG)
                setStroke(dp(1), COLOR_CARD_NORMAL_BORDER)
            }
        }
        topBar.addView(pageBadgeView)

        middleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        leftChevron = createChevronButton("‹") {
            navigateRelativePage(-1)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(52)).apply {
                marginEnd = dp(4)
            }
            visibility = View.GONE
            setOnHoverListener { _, event -> handlePointerHover(event, cardIndex = -1) }
        }

        rightChevron = createChevronButton("›") {
            navigateRelativePage(+1)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(52)).apply {
                marginStart = dp(4)
            }
            visibility = View.GONE
            setOnHoverListener { _, event -> handlePointerHover(event, cardIndex = -1) }
        }

        scrollView = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
            setOnGenericMotionListener { _, event -> handleWheelMotion(event) }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        touchDownX = event.x
                        cancelPageScrollAnimation()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val deltaX = touchDownX - event.x
                        if (currentTotalPages > 1 && currentPageStridePx > 0) {
                            post { snapToNearestPage(deltaX) }
                        }
                    }
                }
                false
            }
        }

        stripLayout = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        for (index in 0 until INITIAL_SLOTS) {
            val slot = createCardSlot(index)
            slot.root.visibility = View.GONE
            cardSlots.add(slot)
        }

        scrollView.addView(stripLayout)
        middleRow.addView(leftChevron)
        middleRow.addView(scrollView)
        middleRow.addView(rightChevron)

        dotsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
            }
            visibility = View.GONE
            setOnHoverListener { _, event -> handlePointerHover(event, cardIndex = -1) }
        }

        panelColumn.addView(topBar)
        panelColumn.addView(middleRow)
        panelColumn.addView(dotsRow)
        rootContainer.addView(panelColumn)

        emptyStateText = TextView(context).apply {
            text = "No recent apps yet"
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(24), dp(18), dp(24), dp(18))
            visibility = View.GONE
            setOnHoverListener { _, event -> handlePointerHover(event, cardIndex = -1) }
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
        cancelPageScrollAnimation()
        if (!attached) return
        try {
            windowManager.removeViewImmediate(rootContainer)
        } catch (_: Throwable) {
        }
        attached = false
        visible = false
        lastLayoutKey = ""
        lastBoundPackages = emptyList()
    }

    fun isVisible(): Boolean = visible

    fun getColumnsPerRow(): Int = currentColumnsPerRow

    fun getCardsPerPage(): Int = currentCardsPerPage.coerceAtLeast(1)

    fun getPaginationSummary(): String {
        return "cols=$currentColumnsPerRow rows=$currentRowsPerPage cardsPerPage=$currentCardsPerPage " +
            "totalPages=$currentTotalPages activeCount=$activeCount page=$currentPage"
    }

    fun show(
        tasks: List<RecentTaskInfo>,
        selectedIndex: Int,
        thumbnailsEnabled: Boolean
    ) {
        if (!attached) attach()
        if (!attached) return

        cancelPageScrollAnimation()
        currentThumbEnabled = thumbnailsEnabled

        val displayBounds = windowManager.currentWindowMetrics.bounds
        val screenW = displayBounds.width().coerceAtLeast(dp(320))
        val screenH = displayBounds.height().coerceAtLeast(dp(320))
        val screenWidthDp = screenW / density
        val screenHeightDp = screenH / density
        val isLandscape = screenW >= screenH

        val count = min(tasks.size, MAX_SLOTS)
        ensureSlots(count)
        activeCount = count

        val grid = HudPaginator.computeGrid(screenWidthDp, screenHeightDp, isLandscape, count)
        val showPaginationChrome = grid.totalPages > 1
        currentColumnsPerRow = grid.columns
        currentRowsPerPage = grid.rows
        currentCardsPerPage = grid.cardsPerPage
        currentTotalPages = grid.totalPages

        val layoutKey = "$screenW:$screenH:$thumbnailsEnabled:$count"
        val pkgOrder = if (count > 0) tasks.take(count).map { it.packageName } else emptyList()
        val canReuseLayout = count > 0 && layoutKey == lastLayoutKey && pkgOrder == lastBoundPackages
        var forceFullSelection = false

        val gapPx = dp(CARD_GAP_DP)
        val pageGapPx = dp(PAGE_GAP_DP)
        val panelHorizontalPadding = dp(28)
        val chevronAllowance = if (showPaginationChrome) dp(60) else 0
        val maxPanelWidth = min((screenW * 0.94f).roundToInt(), dp(1320))
        val maxViewportWidth = (maxPanelWidth - panelHorizontalPadding - chevronAllowance)
            .coerceAtLeast(dp(180))

        val visibleCols = if (grid.rows >= 2) grid.columns else min(count.coerceAtLeast(1), grid.columns)
        val targetCardWidth = if (isLandscape) dp(196) else dp(164)
        val availablePerCard = (maxViewportWidth - gapPx * (visibleCols - 1)) / visibleCols

        val maxPanelHeight = (screenH * 0.84f).roundToInt()
        val verticalChromePx = dp(24) +
            (if (showPaginationChrome) dp(42) else 0) +
            (if (grid.rows >= 2) dp(ROW_GAP_DP) else 0)
        val maxCardHeight = ((maxPanelHeight - verticalChromePx) / grid.rows).coerceAtLeast(dp(100))
        val maxThumbH = (maxCardHeight - dp(CARD_FOOTER_AND_PAD_DP)).coerceAtLeast(dp(64))
        val maxWidthFromHeight = ((maxThumbH * 16) / 10) + dp(CARD_PAD_DP * 2)

        val fitWidth = min(
            min(targetCardWidth, availablePerCard.coerceAtLeast(dp(120))),
            maxWidthFromHeight.coerceAtLeast(dp(120))
        )
        currentCardWidthPx = fitWidth

        val thumbW = (fitWidth - dp(CARD_PAD_DP * 2)).coerceAtLeast(dp(96))
        val thumbH = (thumbW * 10) / 16
        val viewportWidthPx = visibleCols * fitWidth + (visibleCols - 1) * gapPx
        currentPageStridePx = viewportWidthPx + pageGapPx

        if (canReuseLayout) {
            // Fast path: skip removeAllViews/addView and only refresh changed bitmaps
            for (i in 0 until count) {
                val slot = cardSlots[i]
                val task = tasks[i]
                val thumb: Bitmap? = if (thumbnailsEnabled) {
                    thumbnailCache.get(task.taskId, task.packageName)
                } else {
                    null
                }
                if (slot.boundBitmap !== thumb) {
                    slot.boundBitmap = thumb
                    slot.thumbView.animate().cancel()
                    if (thumb != null && !thumb.isRecycled) {
                        applyThumbScaleType(slot.thumbView, thumb)
                        slot.thumbView.setImageBitmap(thumb)
                        slot.thumbView.alpha = if (i == selectedIndex) 1.0f else UNSELECTED_THUMB_ALPHA
                        slot.thumbView.visibility = View.VISIBLE
                        slot.fallbackIconView.visibility = View.GONE
                    } else {
                        slot.thumbView.setImageDrawable(null)
                        slot.thumbView.alpha = UNSELECTED_THUMB_ALPHA
                        slot.thumbView.visibility = View.GONE
                        if (slot.fallbackIconView.drawable == null) {
                            slot.fallbackIconView.setImageDrawable(metadataCache.get(task.packageName).icon)
                        }
                        slot.fallbackIconView.visibility = View.VISIBLE
                    }
                }
            }
        } else {
            forceFullSelection = true
            lastLayoutKey = layoutKey
            lastBoundPackages = pkgOrder
            lastRenderedPage = -1
            lastRenderedBadgeIdx = -1
            lastRenderedBadgeCount = -1

            // Detach cards from previous rows before re-distributing into page grids
            for (pageSlot in pageSlots) {
                pageSlot.row1.removeAllViews()
                pageSlot.row2.removeAllViews()
                pageSlot.row2.visibility = View.GONE
                pageSlot.root.visibility = View.GONE
            }

            if (count == 0) {
                panelColumn.visibility = View.GONE
                emptyStateText.visibility = View.VISIBLE
                for (slot in cardSlots) {
                    slot.root.visibility = View.GONE
                    slot.boundPackageName = null
                    slot.boundIndex = -1
                    slot.boundBitmap = null
                }
                currentPage = 0
            } else {
                emptyStateText.visibility = View.GONE
                panelColumn.visibility = View.VISIBLE

                val svLp = scrollView.layoutParams as LinearLayout.LayoutParams
                svLp.width = viewportWidthPx
                svLp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                scrollView.layoutParams = svLp

                ensurePageSlots(grid.totalPages)
                for (p in 0 until grid.totalPages) {
                    val pageSlot = pageSlots[p]
                    val pLp = pageSlot.root.layoutParams as LinearLayout.LayoutParams
                    pLp.width = viewportWidthPx
                    pLp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    pLp.marginEnd = if (p == grid.totalPages - 1) 0 else pageGapPx
                    pageSlot.root.layoutParams = pLp
                    pageSlot.root.visibility = View.VISIBLE
                }

                for (i in 0 until cardSlots.size) {
                    val slot = cardSlots[i]
                    if (i >= count) {
                        slot.root.visibility = View.GONE
                        slot.boundPackageName = null
                        slot.boundIndex = -1
                        slot.boundBitmap = null
                        continue
                    }

                    val task = tasks[i]
                    val meta = metadataCache.get(task.packageName)
                    val thumb: Bitmap? = if (thumbnailsEnabled) {
                        thumbnailCache.get(task.taskId, task.packageName)
                    } else {
                        null
                    }

                    slot.boundPackageName = task.packageName
                    slot.boundIndex = i
                    slot.boundBitmap = thumb

                    val pageIdx = i / grid.cardsPerPage
                    val indexInPage = i % grid.cardsPerPage
                    val rowIdx = indexInPage / grid.columns
                    val colIdx = indexInPage % grid.columns

                    val pageStart = pageIdx * grid.cardsPerPage
                    val itemsOnPage = min(grid.cardsPerPage, count - pageStart)
                    val itemsInRow = if (rowIdx == 0) {
                        min(grid.columns, itemsOnPage)
                    } else {
                        (itemsOnPage - grid.columns).coerceAtLeast(0)
                    }
                    val isLastInRow = colIdx == itemsInRow - 1

                    val lp = slot.root.layoutParams as LinearLayout.LayoutParams
                    lp.width = fitWidth
                    lp.marginEnd = if (isLastInRow) 0 else gapPx
                    slot.root.layoutParams = lp

                    val thumbLp = slot.thumbContainer.layoutParams as LinearLayout.LayoutParams
                    thumbLp.width = ViewGroup.LayoutParams.MATCH_PARENT
                    thumbLp.height = thumbH
                    slot.thumbContainer.layoutParams = thumbLp

                    slot.placeholderBg.colors = intArrayOf(meta.tintColorTop, meta.tintColorBottom)
                    slot.thumbContainer.background = slot.placeholderBg

                    slot.thumbView.animate().cancel()
                    if (thumb != null && !thumb.isRecycled) {
                        applyThumbScaleType(slot.thumbView, thumb)
                        slot.thumbView.setImageBitmap(thumb)
                        slot.thumbView.alpha = if (i == selectedIndex) 1.0f else UNSELECTED_THUMB_ALPHA
                        slot.thumbView.visibility = View.VISIBLE
                        slot.fallbackIconView.visibility = View.GONE
                    } else {
                        slot.thumbView.setImageDrawable(null)
                        slot.thumbView.alpha = UNSELECTED_THUMB_ALPHA
                        slot.thumbView.visibility = View.GONE
                        slot.fallbackIconView.setImageDrawable(meta.icon)
                        slot.fallbackIconView.visibility = View.VISIBLE
                    }

                    slot.smallIconView.setImageDrawable(meta.icon)
                    slot.labelView.text = meta.label
                    slot.root.visibility = View.VISIBLE

                    val targetRow = if (rowIdx == 0) pageSlots[pageIdx].row1 else pageSlots[pageIdx].row2
                    (slot.root.parent as? ViewGroup)?.removeView(slot.root)
                    targetRow.addView(slot.root)
                }

                for (p in 0 until grid.totalPages) {
                    val pageSlot = pageSlots[p]
                    if (pageSlot.row2.childCount > 0) {
                        val r2Lp = pageSlot.row2.layoutParams as LinearLayout.LayoutParams
                        r2Lp.topMargin = dp(ROW_GAP_DP)
                        pageSlot.row2.layoutParams = r2Lp
                        pageSlot.row2.visibility = View.VISIBLE
                    } else {
                        pageSlot.row2.visibility = View.GONE
                    }
                }
            }
        }

        // Pagination chrome
        topBar.visibility = if (showPaginationChrome) View.VISIBLE else View.GONE
        leftChevron.visibility = if (showPaginationChrome) View.VISIBLE else View.GONE
        rightChevron.visibility = if (showPaginationChrome) View.VISIBLE else View.GONE
        dotsRow.visibility = if (showPaginationChrome) View.VISIBLE else View.GONE
        if (showPaginationChrome) {
            ensureDotViews(grid.totalPages)
        }

        layoutParams.width = ViewGroup.LayoutParams.WRAP_CONTENT
        layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
        layoutParams.flags = buildVisibleFlags()
        applyBlurRadius(enabled = true)

        val wasVisible = visible
        if (!wasVisible) {
            resetHoverState()
            rootContainer.animate().cancel()
            rootContainer.alpha = 0f
            rootContainer.scaleX = 0.97f
            rootContainer.scaleY = 0.97f
        }
        rootContainer.visibility = View.VISIBLE
        visible = true

        try {
            windowManager.updateViewLayout(rootContainer, layoutParams)
        } catch (_: Throwable) {
        }

        if (!wasVisible) {
            rootContainer.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(ENTRANCE_DURATION_MS)
                .setInterpolator(pageInterpolator)
                .start()
        }

        val clampedIndex = if (count > 0) selectedIndex.coerceIn(0, count - 1) else -1
        val targetPage = if (clampedIndex >= 0) HudPaginator.pageForIndex(clampedIndex, grid.cardsPerPage) else 0
        currentPage = targetPage
        applySelectionVisuals(clampedIndex, forceAll = forceFullSelection || !wasVisible)
        updatePaginationChrome(clampedIndex, targetPage)

        // Snap directly to initial page when opening; preserve animated page tracking on refresh
        if (!wasVisible) {
            val targetX = targetPage * currentPageStridePx
            if (scrollView.width > 0) {
                scrollView.scrollTo(targetX, 0)
            } else {
                scrollView.post {
                    if (visible) {
                        scrollView.scrollTo(currentPage * currentPageStridePx, 0)
                    }
                }
            }
        } else {
            scrollToPage(targetPage, animate = false)
        }
    }

    fun updateSelection(selectedIndex: Int) {
        // Keyboard navigation takes control until the pointer actually moves again
        hoverArmed = false
        if (!visible || activeCount <= 0) {
            currentSelectedIndex = selectedIndex
            return
        }

        val clampedIndex = selectedIndex.coerceIn(0, activeCount - 1)
        val previousPage = currentPage
        val targetPage = HudPaginator.pageForIndex(clampedIndex, currentCardsPerPage)
        currentPage = targetPage

        // Instant 0ms highlight snap
        applySelectionVisuals(clampedIndex)
        updatePaginationChrome(clampedIndex, targetPage)

        // Scroll ONLY when crossing a page boundary
        if (HudPaginator.shouldAnimatePageChange(previousPage, targetPage)) {
            scrollToPage(targetPage, animate = true)
        }
    }

    /**
     * Windows-style mouse hover highlight update: snaps the white selection frame immediately
     * without disarming hover tracking or triggering page scroll animations.
     */
    fun updateSelectionFromHover(selectedIndex: Int) {
        if (!visible || activeCount <= 0) return
        val clampedIndex = selectedIndex.coerceIn(0, activeCount - 1)
        applySelectionVisuals(clampedIndex)
        updatePaginationChrome(clampedIndex, currentPage)
    }

    /**
     * Hot-updates a visible card's thumbnail when an async Shizuku TaskSnapshot arrives.
     * Applies a subtle 60ms fade-in only when replacing a placeholder icon (zero flicker on refresh).
     */
    fun updateCardThumbnail(packageName: String, bitmap: Bitmap, animateCrossfade: Boolean) {
        if (!visible || !currentThumbEnabled || bitmap.isRecycled) return
        for (i in 0 until activeCount) {
            val slot = cardSlots[i]
            if (slot.root.visibility != View.VISIBLE || slot.boundPackageName != packageName) continue
            if (slot.boundBitmap === bitmap && slot.thumbView.visibility == View.VISIBLE) continue

            val wasPlaceholder = slot.thumbView.visibility != View.VISIBLE || slot.thumbView.drawable == null
            val targetAlpha = if (i == currentSelectedIndex) 1.0f else UNSELECTED_THUMB_ALPHA

            slot.boundBitmap = bitmap
            slot.thumbView.animate().cancel()
            applyThumbScaleType(slot.thumbView, bitmap)
            slot.thumbView.setImageBitmap(bitmap)
            slot.thumbView.visibility = View.VISIBLE
            slot.fallbackIconView.visibility = View.GONE

            if (animateCrossfade && wasPlaceholder) {
                slot.thumbView.alpha = 0f
                slot.thumbView.animate()
                    .alpha(targetAlpha)
                    .setDuration(CROSSFADE_DURATION_MS)
                    .start()
            } else {
                slot.thumbView.alpha = targetAlpha
            }
        }
    }

    fun hide() {
        cancelPageScrollAnimation()
        resetHoverState()
        rootContainer.animate().cancel()
        rootContainer.alpha = 1f
        rootContainer.scaleX = 1f
        rootContainer.scaleY = 1f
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

    private fun applySelectionVisuals(selectedIndex: Int, forceAll: Boolean = false) {
        val oldIndex = currentSelectedIndex
        currentSelectedIndex = selectedIndex
        if (forceAll) {
            for (i in 0 until activeCount) {
                styleCardSelection(i, isSelected = i == selectedIndex)
            }
            return
        }
        if (oldIndex == selectedIndex) return
        if (oldIndex in 0 until activeCount) {
            styleCardSelection(oldIndex, isSelected = false)
        }
        if (selectedIndex in 0 until activeCount) {
            styleCardSelection(selectedIndex, isSelected = true)
        }
    }

    private fun styleCardSelection(index: Int, isSelected: Boolean) {
        val slot = cardSlots[index]
        slot.root.background = if (isSelected) slot.selectedBg else slot.normalBg
        slot.labelView.setTextColor(if (isSelected) COLOR_TEXT_PRIMARY else COLOR_TEXT_SECONDARY)
        slot.footer.alpha = if (isSelected) 1.0f else 0.88f
        slot.closeBtn.alpha = if (isSelected) 1.0f else UNSELECTED_CLOSE_ALPHA
        if (!isSelected) {
            slot.closeBtn.background = slot.closeNormalBg
        }
        if (slot.thumbView.visibility == View.VISIBLE) {
            slot.thumbView.alpha = if (isSelected) 1.0f else UNSELECTED_THUMB_ALPHA
        }
    }

    private fun updatePaginationChrome(selectedIndex: Int, activePage: Int) {
        if (currentTotalPages <= 1) return
        val displayIdx = (selectedIndex + 1).coerceIn(1, activeCount)
        if (displayIdx != lastRenderedBadgeIdx || activeCount != lastRenderedBadgeCount) {
            lastRenderedBadgeIdx = displayIdx
            lastRenderedBadgeCount = activeCount
            pageBadgeView.text = "$displayIdx / $activeCount"
        }

        if (activePage == lastRenderedPage) return
        lastRenderedPage = activePage

        leftChevron.alpha = if (activePage > 0) 0.92f else 0.25f
        leftChevron.isEnabled = activePage > 0
        rightChevron.alpha = if (activePage < currentTotalPages - 1) 0.92f else 0.25f
        rightChevron.isEnabled = activePage < currentTotalPages - 1

        for (i in 0 until dotViews.size) {
            val dot = dotViews[i]
            if (i >= currentTotalPages) {
                dot.visibility = View.GONE
                continue
            }
            val isCurrent = i == activePage
            val lp = dot.layoutParams as LinearLayout.LayoutParams
            lp.width = if (isCurrent) dp(18) else dp(5)
            lp.height = dp(4)
            dot.layoutParams = lp
            (dot.background as? GradientDrawable)?.setColor(
                if (isCurrent) COLOR_DOT_ACTIVE else COLOR_DOT_INACTIVE
            )
            dot.visibility = View.VISIBLE
        }
    }

    private fun scrollToPage(targetPage: Int, animate: Boolean) {
        cancelPageScrollAnimation()
        if (currentTotalPages <= 1 || currentPageStridePx <= 0) return
        val clampedPage = targetPage.coerceIn(0, currentTotalPages - 1)
        val targetX = clampedPage * currentPageStridePx

        if (!animate || scrollView.width == 0) {
            if (scrollView.width > 0) {
                scrollView.scrollTo(targetX, 0)
            } else {
                scrollView.post {
                    if (visible) scrollView.scrollTo(targetX, 0)
                }
            }
            return
        }

        val startX = scrollView.scrollX
        if (startX == targetX) return

        pageScrollAnimator = ObjectAnimator.ofInt(scrollView, "scrollX", startX, targetX).apply {
            duration = PAGE_SLIDE_DURATION_MS
            interpolator = pageInterpolator
            start()
        }
    }

    private fun snapToNearestPage(swipeDeltaX: Float) {
        if (!visible || currentTotalPages <= 1 || currentPageStridePx <= 0) return
        val currentX = scrollView.scrollX
        val basePage = ((currentX + currentPageStridePx / 2) / currentPageStridePx)
            .coerceIn(0, currentTotalPages - 1)

        val flickThresholdPx = dp(48)
        val targetPage = when {
            basePage != currentPage -> basePage
            abs(swipeDeltaX) >= flickThresholdPx && swipeDeltaX > 0f && currentPage < currentTotalPages - 1 ->
                currentPage + 1
            abs(swipeDeltaX) >= flickThresholdPx && swipeDeltaX < 0f && currentPage > 0 ->
                currentPage - 1
            else -> basePage
        }

        if (targetPage != currentPage) {
            val targetIdx = HudPaginator.pageStartIndex(targetPage, currentCardsPerPage)
                .coerceIn(0, (activeCount - 1).coerceAtLeast(0))
            val callback = onPageNavigated
            if (callback != null) {
                callback.invoke(targetIdx)
            } else {
                updateSelection(targetIdx)
            }
        } else {
            scrollToPage(targetPage, animate = true)
        }
    }

    private fun navigateRelativePage(delta: Int) {
        if (!visible || currentTotalPages <= 1 || activeCount <= 0) return
        val targetPage = (currentPage + delta).coerceIn(0, currentTotalPages - 1)
        if (targetPage == currentPage) return
        val targetIdx = HudPaginator.pageStartIndex(targetPage, currentCardsPerPage)
            .coerceIn(0, activeCount - 1)
        val callback = onPageNavigated
        if (callback != null) {
            callback.invoke(targetIdx)
        } else {
            updateSelection(targetIdx)
        }
    }

    private fun cancelPageScrollAnimation() {
        pageScrollAnimator?.cancel()
        pageScrollAnimator = null
    }

    private fun handleWheelMotion(event: MotionEvent): Boolean {
        if (!visible || activeCount <= 1) return false
        if (event.actionMasked != MotionEvent.ACTION_SCROLL) return false
        val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        val hScroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
        val delta = when {
            vScroll < 0f || hScroll > 0f -> +1
            vScroll > 0f || hScroll < 0f -> -1
            else -> 0
        }
        if (delta == 0) return false
        onWheelScroll?.invoke(delta)
        return true
    }

    private fun handlePointerHover(event: MotionEvent, cardIndex: Int): Boolean {
        if (!visible) return false
        val action = event.actionMasked
        if (action != MotionEvent.ACTION_HOVER_ENTER && action != MotionEvent.ACTION_HOVER_MOVE) {
            return false
        }
        val rawX = event.rawX
        val rawY = event.rawY
        if (lastHoverRawX.isNaN() || lastHoverRawY.isNaN()) {
            lastHoverRawX = rawX
            lastHoverRawY = rawY
            return cardIndex >= 0
        }
        if (!hoverArmed) {
            val dx = rawX - lastHoverRawX
            val dy = rawY - lastHoverRawY
            if (dx * dx + dy * dy < hoverMoveSlopPx * hoverMoveSlopPx) {
                return cardIndex >= 0
            }
            hoverArmed = true
        }
        lastHoverRawX = rawX
        lastHoverRawY = rawY

        if (hoverArmed && cardIndex in 0 until activeCount && cardIndex != currentSelectedIndex) {
            val callback = onCardHovered
            if (callback != null) {
                callback.invoke(cardIndex)
            } else {
                updateSelectionFromHover(cardIndex)
            }
        }
        return cardIndex >= 0
    }

    private fun resetHoverState() {
        hoverArmed = false
        lastHoverRawX = Float.NaN
        lastHoverRawY = Float.NaN
    }

    private fun ensurePageSlots(needed: Int) {
        while (pageSlots.size < needed) {
            val row1 = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_HORIZONTAL or Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val row2 = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_HORIZONTAL or Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(ROW_GAP_DP)
                }
                visibility = View.GONE
            }
            val pageRoot = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL or Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                addView(row1)
                addView(row2)
                visibility = View.GONE
            }
            pageSlots.add(PageSlot(root = pageRoot, row1 = row1, row2 = row2))
            stripLayout.addView(pageRoot)
        }
    }

    private fun ensureSlots(needed: Int) {
        val capped = min(needed, MAX_SLOTS)
        while (cardSlots.size < capped) {
            val slot = createCardSlot(cardSlots.size)
            slot.root.visibility = View.GONE
            cardSlots.add(slot)
        }
    }

    private fun ensureDotViews(count: Int) {
        while (dotViews.size < count) {
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(99).toFloat()
                    setColor(COLOR_DOT_INACTIVE)
                }
                layoutParams = LinearLayout.LayoutParams(dp(5), dp(4)).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
            }
            dotViews.add(dot)
            dotsRow.addView(dot)
        }
        for (i in count until dotViews.size) {
            dotViews[i].visibility = View.GONE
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

    private fun createChevronButton(glyph: String, onClick: () -> Unit): TextView {
        val rippleMask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(Color.WHITE)
        }
        return TextView(context).apply {
            text = glyph
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            includeFontPadding = false
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, rippleMask)
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
        }
    }

    private fun createCardSlot(index: Int): CardSlot {
        val cardRadiusPx = dp(14).toFloat()
        val thumbRadiusPx = dp(12).toFloat()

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
            val pad = dp(CARD_PAD_DP)
            setPadding(pad, pad, pad, pad)
            background = normalBg
            isClickable = true
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(currentCardWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val placeholderBg = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(COLOR_PLACEHOLDER_TOP, COLOR_PLACEHOLDER_BOTTOM)
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = thumbRadiusPx
        }

        val thumbContainer = FrameLayout(context).apply {
            background = placeholderBg
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, thumbRadiusPx)
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(110)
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
            val size = dp(48)
            layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
        }

        val closeNormalBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(7).toFloat()
            setColor(COLOR_CLOSE_BG)
            setStroke(dp(1), COLOR_CLOSE_BORDER)
        }

        val closeHoverBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(7).toFloat()
            setColor(COLOR_CLOSE_HOVER_BG)
            setStroke(dp(1), COLOR_CLOSE_HOVER_BORDER)
        }

        val closeBtn = TextView(context).apply {
            text = "×"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            background = closeNormalBg
            alpha = UNSELECTED_CLOSE_ALPHA
            isClickable = true
            isFocusable = false
            contentDescription = "Close app"
            val size = dp(26)
            layoutParams = FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(6)
                marginEnd = dp(6)
            }
        }

        thumbContainer.addView(thumbView)
        thumbContainer.addView(fallbackIconView)
        thumbContainer.addView(closeBtn)
        cardRoot.addView(thumbContainer)

        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7), dp(5), dp(7), dp(5))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(COLOR_FOOTER_BG)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
        }

        val smallIconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            val size = dp(18)
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = dp(6)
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

        val slot = CardSlot(
            root = cardRoot,
            thumbContainer = thumbContainer,
            thumbView = thumbView,
            fallbackIconView = fallbackIconView,
            closeBtn = closeBtn,
            closeNormalBg = closeNormalBg,
            closeHoverBg = closeHoverBg,
            footer = footer,
            smallIconView = smallIconView,
            labelView = labelView,
            selectedBg = selectedBg,
            normalBg = normalBg,
            placeholderBg = placeholderBg,
            boundIndex = index
        )
        cardRoot.setOnClickListener {
            val idx = slot.boundIndex
            if (idx >= 0) onCardClicked(idx)
        }
        cardRoot.setOnHoverListener { _, event ->
            handlePointerHover(event, cardIndex = slot.boundIndex)
        }
        cardRoot.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN &&
                (event.buttonState and MotionEvent.BUTTON_TERTIARY) != 0
            ) {
                val idx = slot.boundIndex
                if (idx >= 0) onCardCloseClicked?.invoke(idx)
                true
            } else {
                false
            }
        }
        cardRoot.setOnGenericMotionListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS &&
                event.actionButton == MotionEvent.BUTTON_TERTIARY
            ) {
                val idx = slot.boundIndex
                if (idx >= 0) onCardCloseClicked?.invoke(idx)
                true
            } else {
                false
            }
        }
        closeBtn.setOnClickListener {
            val idx = slot.boundIndex
            if (idx >= 0) onCardCloseClicked?.invoke(idx)
        }
        closeBtn.setOnHoverListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER -> {
                    closeBtn.background = closeHoverBg
                    closeBtn.alpha = 1.0f
                    handlePointerHover(event, cardIndex = slot.boundIndex)
                }
                MotionEvent.ACTION_HOVER_MOVE -> {
                    handlePointerHover(event, cardIndex = slot.boundIndex)
                }
                MotionEvent.ACTION_HOVER_EXIT -> {
                    closeBtn.background = closeNormalBg
                    closeBtn.alpha = if (slot.boundIndex == currentSelectedIndex) 1.0f else UNSELECTED_CLOSE_ALPHA
                    true
                }
                else -> false
            }
        }
        return slot
    }

    private fun applyThumbScaleType(thumbView: ImageView, bitmap: Bitmap) {
        val desired = if (HudPaginator.shouldFitCenterThumbnail(bitmap.width, bitmap.height)) {
            ImageView.ScaleType.FIT_CENTER
        } else {
            ImageView.ScaleType.CENTER_CROP
        }
        if (thumbView.scaleType != desired) {
            thumbView.scaleType = desired
        }
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    companion object {
        const val MAX_SLOTS = 40
        private const val INITIAL_SLOTS = 12
        private const val CARD_GAP_DP = 10
        private const val ROW_GAP_DP = 10
        private const val PAGE_GAP_DP = 16
        private const val CARD_PAD_DP = 6
        private const val CARD_FOOTER_AND_PAD_DP = 46
        private const val UNSELECTED_THUMB_ALPHA = 0.88f
        private const val UNSELECTED_CLOSE_ALPHA = 0.82f
        private const val PAGE_SLIDE_DURATION_MS = 130L
        private const val ENTRANCE_DURATION_MS = 90L
        private const val CROSSFADE_DURATION_MS = 60L

        private const val COLOR_GLASS_BG = 0xD914161A.toInt()
        private const val COLOR_GLASS_BORDER = 0x2AFFFFFF
        private const val COLOR_BADGE_BG = 0x801C2029.toInt()
        private const val COLOR_CARD_SELECTED_BG = 0x24FFFFFF
        private const val COLOR_CARD_SELECTED_BORDER = Color.WHITE
        private const val COLOR_CARD_NORMAL_BG = 0x661C1F26
        private const val COLOR_CARD_NORMAL_BORDER = 0x1AFFFFFF
        private const val COLOR_FOOTER_BG = 0xCC101216.toInt()
        private const val COLOR_PLACEHOLDER_TOP = 0xFF232834.toInt()
        private const val COLOR_PLACEHOLDER_BOTTOM = 0xFF151820.toInt()
        private const val COLOR_DOT_ACTIVE = 0xFFFFFFFF.toInt()
        private const val COLOR_DOT_INACTIVE = 0x52FFFFFF
        private const val COLOR_TEXT_PRIMARY = 0xF5FFFFFF.toInt()
        private const val COLOR_TEXT_SECONDARY = 0xB8FFFFFF.toInt()
        private const val COLOR_CLOSE_BG = 0xCC262D3A.toInt()
        private const val COLOR_CLOSE_BORDER = 0x70FFFFFF
        private const val COLOR_CLOSE_HOVER_BG = 0xFFE81123.toInt()
        private const val COLOR_CLOSE_HOVER_BORDER = 0x55FFFFFF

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
