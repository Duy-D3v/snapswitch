package com.snapswitch.core

import kotlin.math.max

/**
 * Pure JVM pagination calculator for the horizontal card strip HUD.
 * Keeps card widths comfortable across tablet landscape/portrait orientations
 * and computes exact page indices without any Android framework dependency.
 */
object HudPaginator {

    fun computeCardsPerPage(screenWidthDp: Float, isLandscape: Boolean): Int {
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

    fun shouldAnimatePageChange(previousPage: Int, targetPage: Int): Boolean {
        return previousPage >= 0 && targetPage >= 0 && previousPage != targetPage
    }
}
