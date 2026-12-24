package com.snapswitch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityHealerTest {

    private val pkg = "com.snapswitch"
    private val keyMapper =
        "io.github.sds100.keymapper/io.github.sds100.keymapper.service.MyAccessibilityService"
    private val fullSelf = "com.snapswitch/com.snapswitch.service.SnapSwitchAccessibilityService"
    private val shortSelf = "com.snapswitch/.service.SnapSwitchAccessibilityService"
    private val otherApp = "com.example.tool/com.example.tool.OtherService"

    @Test
    fun parseEnabledServicesHandlesEmptyNullWhitespaceAndDuplicates() {
        assertEquals(emptyList<String>(), AccessibilityHealer.parseEnabledServices(null))
        assertEquals(emptyList<String>(), AccessibilityHealer.parseEnabledServices(""))
        assertEquals(emptyList<String>(), AccessibilityHealer.parseEnabledServices("   "))
        assertEquals(emptyList<String>(), AccessibilityHealer.parseEnabledServices("null"))
        assertEquals(emptyList<String>(), AccessibilityHealer.parseEnabledServices("NULL"))
        assertEquals(
            listOf(keyMapper, fullSelf),
            AccessibilityHealer.parseEnabledServices(" : $keyMapper : $fullSelf :: $keyMapper : ")
        )
    }

    @Test
    fun isServiceListedMatchesFullAndShortComponentFormsOnly() {
        assertTrue(AccessibilityHealer.isServiceListed(fullSelf, pkg))
        assertTrue(AccessibilityHealer.isServiceListed("$keyMapper:$shortSelf", pkg))
        assertFalse(AccessibilityHealer.isServiceListed(keyMapper, pkg))
        assertFalse(
            AccessibilityHealer.isServiceListed(
                "com.snapswitch.other/com.snapswitch.service.SnapSwitchAccessibilityService",
                pkg
            )
        )
        assertFalse(AccessibilityHealer.isServiceListed("null", pkg))
    }

    @Test
    fun buildEnabledServicesListPreservesKeyMapperAndDeduplicatesSelf() {
        // Add when empty / null
        assertEquals(
            fullSelf,
            AccessibilityHealer.buildEnabledServicesList("null", pkg, includeSelf = true)
        )
        // Add preserving existing Key Mapper and other service order
        assertEquals(
            "$keyMapper:$otherApp:$fullSelf",
            AccessibilityHealer.buildEnabledServicesList(
                "$keyMapper:$otherApp",
                pkg,
                includeSelf = true
            )
        )
        // Deduplicate mixed short + full self entries while preserving others verbatim
        assertEquals(
            "$keyMapper:$otherApp:$fullSelf",
            AccessibilityHealer.buildEnabledServicesList(
                "$shortSelf:$keyMapper:$fullSelf:$otherApp:$shortSelf",
                pkg,
                includeSelf = true
            )
        )
        // Remove self cleanly while keeping Key Mapper and other services untouched
        assertEquals(
            "$keyMapper:$otherApp",
            AccessibilityHealer.buildEnabledServicesList(
                "$keyMapper:$shortSelf:$otherApp:$fullSelf",
                pkg,
                includeSelf = false
            )
        )
        // Removing self when sole entry yields empty string
        assertEquals(
            "",
            AccessibilityHealer.buildEnabledServicesList(fullSelf, pkg, includeSelf = false)
        )
    }
}
