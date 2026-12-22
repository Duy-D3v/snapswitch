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
}
