package com.snapswitch.core

import kotlin.math.max

/**
 * Pure JVM pagination & 2-row grid calculator for the tablet Alt+Tab HUD.
 * Keeps card widths comfortable across landscape/portrait orientations
 * and computes exact row/page indices without any Android framework dependency.
 */
object HudPaginator {

    data class GridSpec(
        val columns: Int,
        val rows: Int,
        val maxRowsPerPage: Int,
        val cardsPerPage: Int,
        val totalPages: Int
    )

    fun computeColumnsPerRow(screenWidthDp: Float, isLandscape: Boolean): Int {
        return if (isLandscape) {
            when {
                screenWidthDp >= 1050f -> 6
                screenWidthDp >= 800f -> 5
                screenWidthDp >= 600f -> 4
                else -> 3
            }
        } else {
            when {
                screenWidthDp >= 700f -> 4
                screenWidthDp >= 480f -> 3
                else -> 2
            }
        }
    }

    fun computeCardsPerPage(screenWidthDp: Float, isLandscape: Boolean): Int =
        computeColumnsPerRow(screenWidthDp, isLandscape)

    fun computeMaxRowsPerPage(screenHeightDp: Float): Int =
        if (screenHeightDp >= 440f) 2 else 1

    fun computeGrid(
        screenWidthDp: Float,
        screenHeightDp: Float,
        isLandscape: Boolean,
        itemCount: Int
    ): GridSpec {
        val cols = computeColumnsPerRow(screenWidthDp, isLandscape)
        val maxRows = computeMaxRowsPerPage(screenHeightDp)
        val cardsPerPage = cols * maxRows
        val rows = if (itemCount > cols && maxRows >= 2) 2 else 1
        val pages = totalPages(itemCount, cardsPerPage)
        return GridSpec(
            columns = cols,
            rows = rows,
            maxRowsPerPage = maxRows,
            cardsPerPage = cardsPerPage,
            totalPages = pages
        )
    }

    fun totalPages(itemCount: Int, cardsPerPage: Int): Int {
        if (itemCount <= 0) return 0
        val perPage = max(cardsPerPage, 1)
        return (itemCount + perPage - 1) / perPage
    }

    fun pageForIndex(index: Int, cardsPerPage: Int): Int {
        if (index <= 0) return 0
        val perPage = max(cardsPerPage, 1)
        return index / perPage
    }

    fun pageStartIndex(page: Int, cardsPerPage: Int): Int {
        if (page <= 0) return 0
        val perPage = max(cardsPerPage, 1)
        return page * perPage
    }

    fun visiblePageRange(itemCount: Int, selectedIndex: Int, cardsPerPage: Int): IntRange {
        if (itemCount <= 0) return IntRange.EMPTY
        val perPage = max(cardsPerPage, 1)
        val clampedIndex = selectedIndex.coerceIn(0, itemCount - 1)
        val page = pageForIndex(clampedIndex, perPage)
        val start = pageStartIndex(page, perPage)
        val endExclusive = minOf(start + perPage, itemCount)
        return start until endExclusive
    }

    fun shouldAnimatePageChange(previousPage: Int, targetPage: Int): Boolean {
        return previousPage >= 0 && targetPage >= 0 && previousPage != targetPage
    }

    fun shouldFitCenterThumbnail(bitmapWidth: Int, bitmapHeight: Int): Boolean {
        if (bitmapWidth <= 0 || bitmapHeight <= 0) return false
        return (bitmapWidth.toFloat() / bitmapHeight.toFloat()) < 1.15f
    }
}
