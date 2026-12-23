package com.snapswitch.core

import org.junit.Assert.assertEquals
import org.junit.Test

class FallbackTaskTrackerTest {

    @Test
    fun tracksMruOrderDeduplicatesAndFiltersExcludedPackages() {
        val tracker = FallbackTaskTracker(maxCapacity = 3)

        tracker.recordForeground("com.android.chrome", "org.chromium.Main", 100L)
        tracker.recordForeground("com.miui.home", "com.miui.home.Launcher", 200L)
        tracker.recordForeground("md.obsidian", "md.obsidian.MainActivity", 300L)
        tracker.recordForeground("com.termux", "com.termux.app.TermuxActivity", 400L)
        tracker.recordForeground("com.android.chrome", "org.chromium.Main", 500L)

        assertEquals("com.android.chrome", tracker.currentForegroundPackage)

        val recent = tracker.getRecentTasks(5)
        assertEquals(3, recent.size)
        assertEquals("com.android.chrome", recent[0].packageName)
        assertEquals("com.termux", recent[1].packageName)
        assertEquals("md.obsidian", recent[2].packageName)

        tracker.remove("com.android.chrome")
        assertEquals("com.termux", tracker.currentForegroundPackage)
        assertEquals(2, tracker.size())
    }
}
