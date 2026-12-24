package com.snapswitch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HudPaginatorTest {

    @Test
    fun computesResponsiveBreakpointsForLandscapeAndPortrait() {
        assertEquals(6, HudPaginator.computeCardsPerPage(1280f, isLandscape = true))
        assertEquals(6, HudPaginator.computeCardsPerPage(1050f, isLandscape = true))
        assertEquals(5, HudPaginator.computeCardsPerPage(960f, isLandscape = true))
        assertEquals(4, HudPaginator.computeCardsPerPage(720f, isLandscape = true))
        assertEquals(3, HudPaginator.computeCardsPerPage(540f, isLandscape = true))

        assertEquals(4, HudPaginator.computeCardsPerPage(800f, isLandscape = false))
        assertEquals(4, HudPaginator.computeCardsPerPage(700f, isLandscape = false))
        assertEquals(3, HudPaginator.computeCardsPerPage(600f, isLandscape = false))
        assertEquals(2, HudPaginator.computeCardsPerPage(400f, isLandscape = false))
    }

    @Test
    fun calculatesPagesForNineFifteenAndThirtyApps() {
        assertEquals(0, HudPaginator.totalPages(0, 6))
        assertEquals(1, HudPaginator.totalPages(6, 6))
        assertEquals(2, HudPaginator.totalPages(9, 6))
        assertEquals(3, HudPaginator.totalPages(15, 6))
        assertEquals(5, HudPaginator.totalPages(30, 6))

        assertEquals(0, HudPaginator.pageForIndex(0, 6))
        assertEquals(0, HudPaginator.pageForIndex(5, 6))
        assertEquals(1, HudPaginator.pageForIndex(6, 6))
        assertEquals(1, HudPaginator.pageForIndex(8, 6))
        assertEquals(2, HudPaginator.pageForIndex(14, 6))
        assertEquals(4, HudPaginator.pageForIndex(29, 6))

        assertEquals(0, HudPaginator.pageStartIndex(0, 6))
        assertEquals(6, HudPaginator.pageStartIndex(1, 6))
        assertEquals(12, HudPaginator.pageStartIndex(2, 6))
    }

    @Test
    fun integratesWithCycleStateMachineAcrossPageBoundaries() {
        val sm = CycleStateMachine()
        val itemCount = 9
        val cardsPerPage = 6

        assertEquals(2, HudPaginator.totalPages(itemCount, cardsPerPage))

        // Alt down + Tab -> open HUD at index 1 (page 0)
        sm.onKeyEvent(CycleStateMachine.ACTION_DOWN, CycleStateMachine.KEYCODE_ALT_LEFT)
        val open = sm.onKeyEvent(
            CycleStateMachine.ACTION_DOWN,
            CycleStateMachine.KEYCODE_TAB,
            currentItemCountProvider = { itemCount }
        )
        assertTrue(open.action is CycleStateMachine.Action.OpenHud)
        assertEquals(1, (open.action as CycleStateMachine.Action.OpenHud).initialIndex)
        var currentPage = HudPaginator.pageForIndex(sm.selectedIndex, cardsPerPage)
        assertEquals(0, currentPage)

        // Same-page advance 1 -> 2 does NOT animate page change
        val step2 = sm.onKeyEvent(CycleStateMachine.ACTION_DOWN, CycleStateMachine.KEYCODE_TAB)
        val idx2 = (step2.action as CycleStateMachine.Action.UpdateSelection).selectedIndex
        assertEquals(2, idx2)
        assertFalse(HudPaginator.shouldAnimatePageChange(currentPage, HudPaginator.pageForIndex(idx2, cardsPerPage)))

        // Advance to index 5 (still page 0)
        repeat(3) { sm.onKeyEvent(CycleStateMachine.ACTION_DOWN, CycleStateMachine.KEYCODE_TAB) }
        assertEquals(5, sm.selectedIndex)
        assertEquals(0, HudPaginator.pageForIndex(sm.selectedIndex, cardsPerPage))

        // Cross page boundary forward: 5 -> 6 (page 0 -> 1)
        val crossForward = sm.onKeyEvent(CycleStateMachine.ACTION_DOWN, CycleStateMachine.KEYCODE_TAB)
        val idx6 = (crossForward.action as CycleStateMachine.Action.UpdateSelection).selectedIndex
        assertEquals(6, idx6)
        var nextPage = HudPaginator.pageForIndex(idx6, cardsPerPage)
        assertEquals(1, nextPage)
        assertTrue(HudPaginator.shouldAnimatePageChange(currentPage, nextPage))
        currentPage = nextPage

        // Cross page boundary reverse: 6 -> 5 (page 1 -> 0)
        sm.onKeyEvent(CycleStateMachine.ACTION_DOWN, CycleStateMachine.KEYCODE_SHIFT_LEFT)
        val crossBack = sm.onKeyEvent(CycleStateMachine.ACTION_DOWN, CycleStateMachine.KEYCODE_TAB)
        val idx5 = (crossBack.action as CycleStateMachine.Action.UpdateSelection).selectedIndex
        assertEquals(5, idx5)
        nextPage = HudPaginator.pageForIndex(idx5, cardsPerPage)
        assertEquals(0, nextPage)
        assertTrue(HudPaginator.shouldAnimatePageChange(currentPage, nextPage))
        currentPage = nextPage

        // Move back to index 0, wrap reverse 0 -> 8 (page 0 -> 1)
        sm.setSelectedIndex(0)
        val wrapBack = sm.onKeyEvent(CycleStateMachine.ACTION_DOWN, CycleStateMachine.KEYCODE_TAB)
        val idx8 = (wrapBack.action as CycleStateMachine.Action.UpdateSelection).selectedIndex
        assertEquals(8, idx8)
        nextPage = HudPaginator.pageForIndex(idx8, cardsPerPage)
        assertEquals(1, nextPage)
        assertTrue(HudPaginator.shouldAnimatePageChange(currentPage, nextPage))
        currentPage = nextPage

        // Release Shift, wrap forward 8 -> 0 (page 1 -> 0)
        sm.onKeyEvent(CycleStateMachine.ACTION_UP, CycleStateMachine.KEYCODE_SHIFT_LEFT)
        val wrapForward = sm.onKeyEvent(CycleStateMachine.ACTION_DOWN, CycleStateMachine.KEYCODE_TAB)
        val idx0 = (wrapForward.action as CycleStateMachine.Action.UpdateSelection).selectedIndex
        assertEquals(0, idx0)
        nextPage = HudPaginator.pageForIndex(idx0, cardsPerPage)
        assertEquals(0, nextPage)
        assertTrue(HudPaginator.shouldAnimatePageChange(currentPage, nextPage))
    }

    @Test
    fun computesTwoRowTabletGridAndPagingThresholds() {
        // Landscape tablet 1280x800dp: 6 cols x 2 rows = 12 cards per page
        val singleRow = HudPaginator.computeGrid(1280f, 800f, isLandscape = true, itemCount = 6)
        assertEquals(6, singleRow.columns)
        assertEquals(1, singleRow.rows)
        assertEquals(12, singleRow.cardsPerPage)
        assertEquals(1, singleRow.totalPages)

        val sevenApps = HudPaginator.computeGrid(1280f, 800f, isLandscape = true, itemCount = 7)
        assertEquals(6, sevenApps.columns)
        assertEquals(2, sevenApps.rows)
        assertEquals(12, sevenApps.cardsPerPage)
        assertEquals(1, sevenApps.totalPages)

        val twelveApps = HudPaginator.computeGrid(1280f, 800f, isLandscape = true, itemCount = 12)
        assertEquals(6, twelveApps.columns)
        assertEquals(2, twelveApps.rows)
        assertEquals(1, twelveApps.totalPages)

        val thirteenApps = HudPaginator.computeGrid(1280f, 800f, isLandscape = true, itemCount = 13)
        assertEquals(6, thirteenApps.columns)
        assertEquals(2, thirteenApps.rows)
        assertEquals(2, thirteenApps.totalPages)

        val twentyFiveApps = HudPaginator.computeGrid(1280f, 800f, isLandscape = true, itemCount = 25)
        assertEquals(3, twentyFiveApps.totalPages)

        // Short screen height (< 440dp) stays single row
        val shortScreen = HudPaginator.computeGrid(1280f, 400f, isLandscape = true, itemCount = 8)
        assertEquals(1, shortScreen.maxRowsPerPage)
        assertEquals(1, shortScreen.rows)
        assertEquals(6, shortScreen.cardsPerPage)
        assertEquals(2, shortScreen.totalPages)

        // Portrait tablet 800x1200dp with 7 apps: 4 cols x 2 rows = 8 cards per page -> 1 page
        val portraitSeven = HudPaginator.computeGrid(800f, 1200f, isLandscape = false, itemCount = 7)
        assertEquals(4, portraitSeven.columns)
        assertEquals(2, portraitSeven.rows)
        assertEquals(8, portraitSeven.cardsPerPage)
        assertEquals(1, portraitSeven.totalPages)
    }

    @Test
    fun computesVisiblePageRangeForAllEdgeCases() {
        // Empty and negative item counts
        assertEquals(IntRange.EMPTY, HudPaginator.visiblePageRange(itemCount = 0, selectedIndex = 0, cardsPerPage = 6))
        assertEquals(IntRange.EMPTY, HudPaginator.visiblePageRange(itemCount = -3, selectedIndex = 1, cardsPerPage = 6))

        // Single page
        assertEquals(0..3, HudPaginator.visiblePageRange(itemCount = 4, selectedIndex = 1, cardsPerPage = 6))

        // Page 0 and Page 1
        assertEquals(0..5, HudPaginator.visiblePageRange(itemCount = 15, selectedIndex = 0, cardsPerPage = 6))
        assertEquals(0..5, HudPaginator.visiblePageRange(itemCount = 15, selectedIndex = 5, cardsPerPage = 6))
        assertEquals(6..11, HudPaginator.visiblePageRange(itemCount = 15, selectedIndex = 6, cardsPerPage = 6))
        assertEquals(6..11, HudPaginator.visiblePageRange(itemCount = 15, selectedIndex = 11, cardsPerPage = 6))

        // Partial last page
        assertEquals(12..14, HudPaginator.visiblePageRange(itemCount = 15, selectedIndex = 12, cardsPerPage = 6))
        assertEquals(12..14, HudPaginator.visiblePageRange(itemCount = 15, selectedIndex = 14, cardsPerPage = 6))

        // Out-of-range selectedIndex clamped safely
        assertEquals(0..5, HudPaginator.visiblePageRange(itemCount = 15, selectedIndex = -5, cardsPerPage = 6))
        assertEquals(12..14, HudPaginator.visiblePageRange(itemCount = 15, selectedIndex = 99, cardsPerPage = 6))

        // Zero / negative cardsPerPage clamped to 1
        assertEquals(2..2, HudPaginator.visiblePageRange(itemCount = 5, selectedIndex = 2, cardsPerPage = 0))
        assertEquals(2..2, HudPaginator.visiblePageRange(itemCount = 5, selectedIndex = 2, cardsPerPage = -4))
    }

    @Test
    fun shouldFitCenterThumbnailHandlesPortraitSquareLandscapeAndInvalidSizes() {
        assertTrue(HudPaginator.shouldFitCenterThumbnail(180, 300))
        assertTrue(HudPaginator.shouldFitCenterThumbnail(300, 300))
        assertFalse(HudPaginator.shouldFitCenterThumbnail(480, 300))
        assertFalse(HudPaginator.shouldFitCenterThumbnail(1600, 900))
        assertFalse(HudPaginator.shouldFitCenterThumbnail(0, 300))
        assertFalse(HudPaginator.shouldFitCenterThumbnail(300, -10))
    }
}
