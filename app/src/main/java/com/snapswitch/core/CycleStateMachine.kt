package com.snapswitch.core

/**
 * Pure JVM state machine for desktop-grade Alt+Tab cycling.
 *
 * Coexistence guarantee (Key Mapper Alt+C/T/G/E/Y/F4):
 * - NEVER consumes Alt ACTION_DOWN.
 * - NEVER consumes Shift keys.
 * - NEVER consumes unrelated Alt+<key> combinations.
 * - Consumes trigger key ONLY while Alt is held (plus matching trigger UP).
 * - Consumes DPAD_LEFT/RIGHT, ESCAPE, and Alt ACTION_UP ONLY while the HUD is visible.
 */
class CycleStateMachine(
    private var triggerKeyCode: Int = KEYCODE_TAB
) {
    sealed interface Action {
        data object None : Action
        data class OpenHud(val initialIndex: Int) : Action
        data class UpdateSelection(val selectedIndex: Int) : Action
        data class CommitSelection(val selectedIndex: Int) : Action
        data class CloseSelected(val selectedIndex: Int) : Action
        data object CancelHud : Action
    }

    data class KeyResult(
        val consumed: Boolean,
        val action: Action
    )

    var isHudVisible: Boolean = false
        private set

    var selectedIndex: Int = -1
        private set

    var itemCount: Int = 0
        private set

    private var altLeftHeld: Boolean = false
    private var altRightHeld: Boolean = false
    private var shiftLeftHeld: Boolean = false
    private var shiftRightHeld: Boolean = false
    private var consumedTriggerDown: Boolean = false
    private var consumedEscapeDown: Boolean = false
    private var columnsPerRow: Int = 1

    val isAltHeld: Boolean
        get() = altLeftHeld || altRightHeld

    val isShiftHeld: Boolean
        get() = shiftLeftHeld || shiftRightHeld

    fun setTriggerKeyCode(keyCode: Int) {
        triggerKeyCode = keyCode
    }

    fun getTriggerKeyCode(): Int = triggerKeyCode

    fun setColumnsPerRow(columns: Int) {
        columnsPerRow = columns.coerceAtLeast(1)
    }

    /**
     * Processes a hardware key event.
     *
     * @param action [ACTION_DOWN] (0) or [ACTION_UP] (1)
     * @param keyCode Android KeyEvent keyCode
     * @param repeatCount KeyEvent repeat count
     * @param metaAltPressed Whether KeyEvent reports Alt modifier active
     * @param metaShiftPressed Whether KeyEvent reports Shift modifier active
     * @param currentItemCountProvider Invoked ONLY when opening the HUD to obtain the current app count
     */
    fun onKeyEvent(
        action: Int,
        keyCode: Int,
        repeatCount: Int = 0,
        metaAltPressed: Boolean = false,
        metaShiftPressed: Boolean = false,
        currentItemCountProvider: () -> Int = { itemCount }
    ): KeyResult {
        // 1. Track Alt keys passively
        if (keyCode == KEYCODE_ALT_LEFT || keyCode == KEYCODE_ALT_RIGHT) {
            return handleAltKey(action, keyCode)
        }

        // 2. Track Shift keys passively (never consumed)
        if (keyCode == KEYCODE_SHIFT_LEFT || keyCode == KEYCODE_SHIFT_RIGHT) {
            updateShiftState(action, keyCode)
            return KeyResult(consumed = false, action = Action.None)
        }

        val altActive = isAltHeld || metaAltPressed
        val shiftActive = isShiftHeld || metaShiftPressed

        // 3. Configured trigger key (Tab / Grave / Q)
        if (keyCode == triggerKeyCode) {
            return handleTriggerKey(action, repeatCount, altActive, shiftActive, currentItemCountProvider)
        }

        // 4. Navigation & Cancel keys — ONLY active when HUD is visible
        if (isHudVisible) {
            return when (keyCode) {
                KEYCODE_DPAD_RIGHT -> handleArrowKey(action, forward = true)
                KEYCODE_DPAD_LEFT -> handleArrowKey(action, forward = false)
                KEYCODE_DPAD_DOWN -> handleVerticalArrowKey(action, down = true)
                KEYCODE_DPAD_UP -> handleVerticalArrowKey(action, down = false)
                KEYCODE_FORWARD_DEL -> handleDeleteKey(action)
                KEYCODE_ESCAPE -> handleEscapeKey(action)
                else -> KeyResult(consumed = false, action = Action.None)
            }
        }

        // Handle stray ESCAPE UP right after HUD was canceled by ESCAPE DOWN
        if (keyCode == KEYCODE_ESCAPE && action == ACTION_UP && consumedEscapeDown) {
            consumedEscapeDown = false
            return KeyResult(consumed = true, action = Action.None)
        }

        // 5. All other keys (including Alt+C/T/G/E/Y/F4 for Key Mapper) pass through untouched
        return KeyResult(consumed = false, action = Action.None)
    }

    private fun handleAltKey(action: Int, keyCode: Int): KeyResult {
        when (action) {
            ACTION_DOWN -> {
                if (keyCode == KEYCODE_ALT_LEFT) altLeftHeld = true else altRightHeld = true
                // CRITICAL: NEVER consume Alt ACTION_DOWN so Key Mapper & apps continue receiving Alt
                return KeyResult(consumed = false, action = Action.None)
            }

            ACTION_UP -> {
                if (keyCode == KEYCODE_ALT_LEFT) altLeftHeld = false else altRightHeld = false
                if (!isAltHeld && isHudVisible) {
                    val commitIdx = selectedIndex
                    isHudVisible = false
                    selectedIndex = -1
                    itemCount = 0
                    consumedTriggerDown = false
                    return if (commitIdx >= 0) {
                        KeyResult(consumed = true, action = Action.CommitSelection(commitIdx))
                    } else {
                        KeyResult(consumed = true, action = Action.CancelHud)
                    }
                }
                return KeyResult(consumed = false, action = Action.None)
            }

            else -> return KeyResult(consumed = false, action = Action.None)
        }
    }

    private fun updateShiftState(action: Int, keyCode: Int) {
        val pressed = action == ACTION_DOWN
        if (keyCode == KEYCODE_SHIFT_LEFT) {
            shiftLeftHeld = pressed
        } else {
            shiftRightHeld = pressed
        }
    }

    private fun handleTriggerKey(
        action: Int,
        repeatCount: Int,
        altActive: Boolean,
        shiftActive: Boolean,
        currentItemCountProvider: () -> Int
    ): KeyResult {
        return when (action) {
            ACTION_DOWN -> {
                if (!altActive && !isHudVisible) {
                    return KeyResult(consumed = false, action = Action.None)
                }
                consumedTriggerDown = true
                if (repeatCount > 0) {
                    // Consume auto-repeat while Alt held without overshooting selection
                    return KeyResult(consumed = true, action = Action.None)
                }

                if (!isHudVisible) {
                    val count = currentItemCountProvider().coerceAtLeast(0)
                    itemCount = count
                    if (count == 0) {
                        // Still open empty/fallback HUD state or stay clean; allow HUD controller to decide
                        isHudVisible = true
                        selectedIndex = -1
                        return KeyResult(consumed = true, action = Action.OpenHud(-1))
                    }
                    // Select index 1 (previous app) when >= 2 apps; reverse if Shift held
                    val initial = when {
                        count == 1 -> 0
                        shiftActive -> count - 1
                        else -> 1
                    }
                    isHudVisible = true
                    selectedIndex = initial
                    KeyResult(consumed = true, action = Action.OpenHud(initial))
                } else {
                    if (itemCount <= 0) {
                        return KeyResult(consumed = true, action = Action.None)
                    }
                    val next = stepIndex(selectedIndex, itemCount, forward = !shiftActive)
                    selectedIndex = next
                    KeyResult(consumed = true, action = Action.UpdateSelection(next))
                }
            }

            ACTION_UP -> {
                if (consumedTriggerDown || isHudVisible) {
                    consumedTriggerDown = false
                    KeyResult(consumed = true, action = Action.None)
                } else {
                    KeyResult(consumed = false, action = Action.None)
                }
            }

            else -> KeyResult(consumed = false, action = Action.None)
        }
    }

    private fun handleArrowKey(action: Int, forward: Boolean): KeyResult {
        return when (action) {
            ACTION_DOWN -> {
                if (itemCount <= 0) {
                    KeyResult(consumed = true, action = Action.None)
                } else {
                    val next = stepIndex(selectedIndex, itemCount, forward = forward)
                    selectedIndex = next
                    KeyResult(consumed = true, action = Action.UpdateSelection(next))
                }
            }

            ACTION_UP -> KeyResult(consumed = true, action = Action.None)
            else -> KeyResult(consumed = false, action = Action.None)
        }
    }

    private fun handleVerticalArrowKey(action: Int, down: Boolean): KeyResult {
        return when (action) {
            ACTION_DOWN -> {
                if (itemCount <= 0 || columnsPerRow <= 1) {
                    return KeyResult(consumed = true, action = Action.None)
                }
                val base = if (selectedIndex in 0 until itemCount) selectedIndex else 0
                val target = if (down) {
                    val candidate = base + columnsPerRow
                    val nextRowStart = ((base / columnsPerRow) + 1) * columnsPerRow
                    when {
                        candidate < itemCount -> candidate
                        nextRowStart < itemCount -> itemCount - 1
                        else -> -1
                    }
                } else {
                    val candidate = base - columnsPerRow
                    if (candidate >= 0) candidate else -1
                }
                if (target >= 0 && target != base) {
                    selectedIndex = target
                    KeyResult(consumed = true, action = Action.UpdateSelection(target))
                } else {
                    KeyResult(consumed = true, action = Action.None)
                }
            }

            ACTION_UP -> KeyResult(consumed = true, action = Action.None)
            else -> KeyResult(consumed = false, action = Action.None)
        }
    }

    private fun handleDeleteKey(action: Int): KeyResult {
        return when (action) {
            ACTION_DOWN -> {
                if (selectedIndex in 0 until itemCount) {
                    KeyResult(consumed = true, action = Action.CloseSelected(selectedIndex))
                } else {
                    KeyResult(consumed = true, action = Action.None)
                }
            }

            ACTION_UP -> KeyResult(consumed = true, action = Action.None)
            else -> KeyResult(consumed = false, action = Action.None)
        }
    }

    private fun handleEscapeKey(action: Int): KeyResult {
        return when (action) {
            ACTION_DOWN -> {
                consumedEscapeDown = true
                isHudVisible = false
                selectedIndex = -1
                itemCount = 0
                consumedTriggerDown = false
                KeyResult(consumed = true, action = Action.CancelHud)
            }

            ACTION_UP -> {
                consumedEscapeDown = false
                KeyResult(consumed = true, action = Action.None)
            }

            else -> KeyResult(consumed = false, action = Action.None)
        }
    }

    /**
     * Updates item count if the recent list refreshes asynchronously while HUD is open.
     */
    fun updateItemCount(newCount: Int) {
        if (!isHudVisible) return
        itemCount = newCount.coerceAtLeast(0)
        selectedIndex = when {
            itemCount == 0 -> -1
            selectedIndex < 0 -> if (itemCount >= 2) 1 else 0
            selectedIndex >= itemCount -> itemCount - 1
            else -> selectedIndex
        }
    }

    /**
     * Synchronizes selection when the user flips pages via chevron buttons or horizontal swipe.
     */
    fun setSelectedIndex(index: Int) {
        if (!isHudVisible || itemCount <= 0) return
        selectedIndex = index.coerceIn(0, itemCount - 1)
    }

    /**
     * Called when user taps outside HUD or system dismisses overlay.
     */
    fun onExternalDismiss() {
        isHudVisible = false
        selectedIndex = -1
        itemCount = 0
        consumedTriggerDown = false
        consumedEscapeDown = false
    }

    /**
     * Called when user directly taps a card in the HUD.
     */
    fun onCardClicked(index: Int): Action {
        isHudVisible = false
        selectedIndex = -1
        itemCount = 0
        consumedTriggerDown = false
        consumedEscapeDown = false
        return if (index >= 0) Action.CommitSelection(index) else Action.CancelHud
    }

    /**
     * Resets all modifier and HUD state (e.g., on screen off or service interrupt).
     */
    fun resetAll() {
        altLeftHeld = false
        altRightHeld = false
        shiftLeftHeld = false
        shiftRightHeld = false
        onExternalDismiss()
    }

    private fun stepIndex(current: Int, count: Int, forward: Boolean): Int {
        if (count <= 0) return -1
        val base = if (current in 0 until count) current else 0
        return if (forward) {
            (base + 1) % count
        } else {
            (base - 1 + count) % count
        }
    }

    companion object {
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1

        const val KEYCODE_DPAD_UP = 19
        const val KEYCODE_DPAD_DOWN = 20
        const val KEYCODE_DPAD_LEFT = 21
        const val KEYCODE_DPAD_RIGHT = 22
        const val KEYCODE_Q = 45
        const val KEYCODE_ALT_LEFT = 57
        const val KEYCODE_ALT_RIGHT = 58
        const val KEYCODE_SHIFT_LEFT = 59
        const val KEYCODE_SHIFT_RIGHT = 60
        const val KEYCODE_TAB = 61
        const val KEYCODE_GRAVE = 68
        const val KEYCODE_ESCAPE = 111
        const val KEYCODE_FORWARD_DEL = 112
    }
}
