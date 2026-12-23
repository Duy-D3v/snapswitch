package com.snapswitch.core

import com.snapswitch.core.CycleStateMachine.Action
import com.snapswitch.core.CycleStateMachine.Companion.ACTION_DOWN
import com.snapswitch.core.CycleStateMachine.Companion.ACTION_UP
import com.snapswitch.core.CycleStateMachine.Companion.KEYCODE_ALT_LEFT
import com.snapswitch.core.CycleStateMachine.Companion.KEYCODE_DPAD_DOWN
import com.snapswitch.core.CycleStateMachine.Companion.KEYCODE_DPAD_LEFT
import com.snapswitch.core.CycleStateMachine.Companion.KEYCODE_DPAD_RIGHT
import com.snapswitch.core.CycleStateMachine.Companion.KEYCODE_DPAD_UP
import com.snapswitch.core.CycleStateMachine.Companion.KEYCODE_ESCAPE
import com.snapswitch.core.CycleStateMachine.Companion.KEYCODE_FORWARD_DEL
import com.snapswitch.core.CycleStateMachine.Companion.KEYCODE_GRAVE
import com.snapswitch.core.CycleStateMachine.Companion.KEYCODE_Q
import com.snapswitch.core.CycleStateMachine.Companion.KEYCODE_SHIFT_LEFT
import com.snapswitch.core.CycleStateMachine.Companion.KEYCODE_TAB
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CycleStateMachineTest {

    @Test
    fun forwardCyclingWrapAroundAndAltReleaseCommit() {
        val sm = CycleStateMachine(KEYCODE_TAB)

        // Alt DOWN is NEVER consumed
        val altDown = sm.onKeyEvent(ACTION_DOWN, KEYCODE_ALT_LEFT)
        assertFalse(altDown.consumed)
        assertEquals(Action.None, altDown.action)
        assertFalse(sm.isHudVisible)

        // First Tab tap opens HUD and selects index 1 (previous app)
        val tab1 = sm.onKeyEvent(ACTION_DOWN, KEYCODE_TAB, metaAltPressed = true) { 4 }
        assertTrue(tab1.consumed)
        assertEquals(Action.OpenHud(1), tab1.action)
        assertTrue(sm.isHudVisible)
        assertTrue(sm.onKeyEvent(ACTION_UP, KEYCODE_TAB, metaAltPressed = true).consumed)

        // Second Tab tap -> index 2
        val tab2 = sm.onKeyEvent(ACTION_DOWN, KEYCODE_TAB, metaAltPressed = true)
        assertTrue(tab2.consumed)
        assertEquals(Action.UpdateSelection(2), tab2.action)
        assertTrue(sm.onKeyEvent(ACTION_UP, KEYCODE_TAB, metaAltPressed = true).consumed)

        // Third Tab tap -> index 3
        assertEquals(Action.UpdateSelection(3), sm.onKeyEvent(ACTION_DOWN, KEYCODE_TAB, metaAltPressed = true).action)
        sm.onKeyEvent(ACTION_UP, KEYCODE_TAB, metaAltPressed = true)

        // Fourth Tab tap wraps around -> index 0
        assertEquals(Action.UpdateSelection(0), sm.onKeyEvent(ACTION_DOWN, KEYCODE_TAB, metaAltPressed = true).action)
        sm.onKeyEvent(ACTION_UP, KEYCODE_TAB, metaAltPressed = true)

        // Releasing Alt commits index 0 and consumes Alt UP because HUD was visible
        val altUp = sm.onKeyEvent(ACTION_UP, KEYCODE_ALT_LEFT)
        assertTrue(altUp.consumed)
        assertEquals(Action.CommitSelection(0), altUp.action)
        assertFalse(sm.isHudVisible)
    }

    @Test
    fun shiftTabReverseCyclingAndWrapAround() {
        val sm = CycleStateMachine(KEYCODE_TAB)

        sm.onKeyEvent(ACTION_DOWN, KEYCODE_ALT_LEFT)
        assertEquals(Action.OpenHud(1), sm.onKeyEvent(ACTION_DOWN, KEYCODE_TAB) { 4 }.action)
        sm.onKeyEvent(ACTION_UP, KEYCODE_TAB)

        // Hold Shift (never consumed)
        val shiftDown = sm.onKeyEvent(ACTION_DOWN, KEYCODE_SHIFT_LEFT)
        assertFalse(shiftDown.consumed)

        // Reverse: 1 -> 0 -> 3 -> 2
        assertEquals(Action.UpdateSelection(0), sm.onKeyEvent(ACTION_DOWN, KEYCODE_TAB, metaShiftPressed = true).action)
        sm.onKeyEvent(ACTION_UP, KEYCODE_TAB)
        assertEquals(Action.UpdateSelection(3), sm.onKeyEvent(ACTION_DOWN, KEYCODE_TAB, metaShiftPressed = true).action)
        sm.onKeyEvent(ACTION_UP, KEYCODE_TAB)
        assertEquals(Action.UpdateSelection(2), sm.onKeyEvent(ACTION_DOWN, KEYCODE_TAB, metaShiftPressed = true).action)
        sm.onKeyEvent(ACTION_UP, KEYCODE_TAB)

        assertFalse(sm.onKeyEvent(ACTION_UP, KEYCODE_SHIFT_LEFT).consumed)

        val commit = sm.onKeyEvent(ACTION_UP, KEYCODE_ALT_LEFT)
        assertTrue(commit.consumed)
        assertEquals(Action.CommitSelection(2), commit.action)
    }

    @Test
    fun dpadNavigationAndEscapeCancelOnlyActiveWhenHudVisible() {
        val sm = CycleStateMachine(KEYCODE_TAB)

        // When HUD is closed, arrows and Escape pass through untouched
        assertFalse(sm.onKeyEvent(ACTION_DOWN, KEYCODE_DPAD_LEFT).consumed)
        assertFalse(sm.onKeyEvent(ACTION_DOWN, KEYCODE_DPAD_RIGHT).consumed)
        assertFalse(sm.onKeyEvent(ACTION_DOWN, KEYCODE_ESCAPE).consumed)

        // Open HUD with 3 apps -> index 1
        sm.onKeyEvent(ACTION_DOWN, KEYCODE_ALT_LEFT)
        assertEquals(Action.OpenHud(1), sm.onKeyEvent(ACTION_DOWN, KEYCODE_TAB) { 3 }.action)
        sm.onKeyEvent(ACTION_UP, KEYCODE_TAB)

        // DPAD_RIGHT -> 2, DPAD_LEFT -> 1, DPAD_LEFT -> 0, DPAD_LEFT -> 2
        assertEquals(Action.UpdateSelection(2), sm.onKeyEvent(ACTION_DOWN, KEYCODE_DPAD_RIGHT).action)
        assertTrue(sm.onKeyEvent(ACTION_UP, KEYCODE_DPAD_RIGHT).consumed)
        assertEquals(Action.UpdateSelection(1), sm.onKeyEvent(ACTION_DOWN, KEYCODE_DPAD_LEFT).action)
        assertEquals(Action.UpdateSelection(0), sm.onKeyEvent(ACTION_DOWN, KEYCODE_DPAD_LEFT).action)
        assertEquals(Action.UpdateSelection(2), sm.onKeyEvent(ACTION_DOWN, KEYCODE_DPAD_LEFT).action)

        // Escape cancels HUD without switching
        val escDown = sm.onKeyEvent(ACTION_DOWN, KEYCODE_ESCAPE)
        assertTrue(escDown.consumed)
        assertEquals(Action.CancelHud, escDown.action)
        assertFalse(sm.isHudVisible)
        assertTrue(sm.onKeyEvent(ACTION_UP, KEYCODE_ESCAPE).consumed)

        // Releasing Alt after Escape cancel does NOT commit and does NOT consume Alt UP
        val altUp = sm.onKeyEvent(ACTION_UP, KEYCODE_ALT_LEFT)
        assertFalse(altUp.consumed)
        assertEquals(Action.None, altUp.action)
    }

    @Test
    fun passesThroughKeyMapperCombosUntouched() {
        val sm = CycleStateMachine(KEYCODE_TAB)
        // KeyEvent keycodes for C(31), T(48), G(35), E(33), Y(53), F4(134)
        val keyMapperKeys = listOf(31, 48, 35, 33, 53, 134)

        for (code in keyMapperKeys) {
            val altDown = sm.onKeyEvent(ACTION_DOWN, KEYCODE_ALT_LEFT)
            assertFalse("Alt DOWN must never be consumed", altDown.consumed)

            val keyDown = sm.onKeyEvent(ACTION_DOWN, code, metaAltPressed = true)
            assertFalse("Alt+$code DOWN must pass through to Key Mapper", keyDown.consumed)
            assertEquals(Action.None, keyDown.action)

            val keyUp = sm.onKeyEvent(ACTION_UP, code, metaAltPressed = true)
            assertFalse("Alt+$code UP must pass through to Key Mapper", keyUp.consumed)

            val altUp = sm.onKeyEvent(ACTION_UP, KEYCODE_ALT_LEFT)
            assertFalse("Alt UP must not be consumed when HUD was never opened", altUp.consumed)
            assertEquals(Action.None, altUp.action)
        }
    }

    @Test
    fun supportsConfigurableTriggerKeysAndKeyRepeatSuppression() {
        val sm = CycleStateMachine(KEYCODE_GRAVE)

        // Alt+Tab should pass through when Grave is configured
        sm.onKeyEvent(ACTION_DOWN, KEYCODE_ALT_LEFT)
        assertFalse(sm.onKeyEvent(ACTION_DOWN, KEYCODE_TAB, metaAltPressed = true).consumed)

        // Alt+Grave opens HUD
        val open = sm.onKeyEvent(ACTION_DOWN, KEYCODE_GRAVE, metaAltPressed = true) { 3 }
        assertTrue(open.consumed)
        assertEquals(Action.OpenHud(1), open.action)

        // Key repeat is consumed without changing selection
        val repeat = sm.onKeyEvent(ACTION_DOWN, KEYCODE_GRAVE, repeatCount = 1, metaAltPressed = true)
        assertTrue(repeat.consumed)
        assertEquals(Action.None, repeat.action)
        assertEquals(1, sm.selectedIndex)

        sm.onKeyEvent(ACTION_UP, KEYCODE_GRAVE)
        assertEquals(Action.CommitSelection(1), sm.onKeyEvent(ACTION_UP, KEYCODE_ALT_LEFT).action)

        // Switch trigger to Alt+Q
        sm.setTriggerKeyCode(KEYCODE_Q)
        sm.onKeyEvent(ACTION_DOWN, KEYCODE_ALT_LEFT)
        assertEquals(Action.OpenHud(0), sm.onKeyEvent(ACTION_DOWN, KEYCODE_Q) { 1 }.action)
        assertEquals(Action.CommitSelection(0), sm.onCardClicked(0))
        assertFalse(sm.isHudVisible)
    }

    @Test
    fun supportsVerticalDpadNavigationInTwoRowGridAndHoverCommit() {
        val sm = CycleStateMachine()
        sm.setColumnsPerRow(6)

        // DPAD_UP/DOWN pass through untouched when HUD is closed
        assertFalse(sm.onKeyEvent(ACTION_DOWN, KEYCODE_DPAD_DOWN).consumed)
        assertFalse(sm.onKeyEvent(ACTION_DOWN, KEYCODE_DPAD_UP).consumed)

        // Open HUD with 7 apps (row 1: 0..5, row 2: 6)
        sm.onKeyEvent(ACTION_DOWN, KEYCODE_ALT_LEFT)
        val open = sm.onKeyEvent(ACTION_DOWN, KEYCODE_TAB) { 7 }
        assertEquals(Action.OpenHud(1), open.action)

        // Jump from index 0 down to row 2 (index 6)
        sm.setSelectedIndex(0)
        val downFrom0 = sm.onKeyEvent(ACTION_DOWN, KEYCODE_DPAD_DOWN)
        assertTrue(downFrom0.consumed)
        assertEquals(Action.UpdateSelection(6), downFrom0.action)

        // Jump from index 6 back up to index 0
        val upFrom6 = sm.onKeyEvent(ACTION_DOWN, KEYCODE_DPAD_UP)
        assertTrue(upFrom6.consumed)
        assertEquals(Action.UpdateSelection(0), upFrom6.action)

        // From index 3 down clamps to last item in shorter row 2 (index 6)
        sm.setSelectedIndex(3)
        val downFrom3 = sm.onKeyEvent(ACTION_DOWN, KEYCODE_DPAD_DOWN)
        assertTrue(downFrom3.consumed)
        assertEquals(Action.UpdateSelection(6), downFrom3.action)

        // Hover selects index 4; releasing Alt commits index 4
        sm.setSelectedIndex(4)
        val release = sm.onKeyEvent(ACTION_UP, KEYCODE_ALT_LEFT)
        assertTrue(release.consumed)
        assertEquals(Action.CommitSelection(4), release.action)
    }

    @Test
    fun deleteKeyClosesSelectedAppOnlyWhenHudIsVisible() {
        val sm = CycleStateMachine()
        assertFalse(sm.onKeyEvent(ACTION_DOWN, KEYCODE_FORWARD_DEL).consumed)

        sm.onKeyEvent(ACTION_DOWN, KEYCODE_ALT_LEFT)
        sm.onKeyEvent(ACTION_DOWN, KEYCODE_TAB) { 4 }
        assertEquals(1, sm.selectedIndex)

        val close = sm.onKeyEvent(ACTION_DOWN, KEYCODE_FORWARD_DEL)
        assertTrue(close.consumed)
        assertEquals(Action.CloseSelected(1), close.action)
        assertTrue(sm.onKeyEvent(ACTION_UP, KEYCODE_FORWARD_DEL).consumed)

        sm.onExternalDismiss()
        assertFalse(sm.onKeyEvent(ACTION_DOWN, KEYCODE_FORWARD_DEL).consumed)
    }

    @Test
    fun quickTapAltTabCommitsPreviousAppImmediately() {
        val sm = CycleStateMachine(KEYCODE_TAB)
        sm.onKeyEvent(ACTION_DOWN, KEYCODE_ALT_LEFT)
        val open = sm.onKeyEvent(ACTION_DOWN, KEYCODE_TAB) { 5 }
        assertEquals(Action.OpenHud(1), open.action)
        sm.onKeyEvent(ACTION_UP, KEYCODE_TAB)
        val release = sm.onKeyEvent(ACTION_UP, KEYCODE_ALT_LEFT)
        assertTrue(release.consumed)
        assertEquals(Action.CommitSelection(1), release.action)
        assertFalse(sm.isHudVisible)
    }
}
