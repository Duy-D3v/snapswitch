package com.snapswitch.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import com.snapswitch.RecentTaskInfo
import com.snapswitch.SnapSwitchApp
import com.snapswitch.core.SnapSwitchPrefs
import com.snapswitch.core.ThumbnailCache
import com.snapswitch.service.AppMetadataCache
import com.snapswitch.service.HudOverlayController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34, 35], application = SnapSwitchApp::class)
class MainActivityLaunchTest {

    @Test
    fun launchesMainActivityCleanlyAcrossLifecycle() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()

        assertNotNull(activity)
        assertFalse(activity.isFinishing)
        assertNotNull(activity.window.decorView)
        assertTrue(activity.window.decorView.findViewById<android.view.View>(android.R.id.content) != null)

        controller.pause()
        controller.resume()
        controller.newIntent(Intent().putExtra("verify", "status"))
        controller.destroy()
    }

    @Test
    fun createsHudOverlayControllerWithoutCrashing() {
        val app = RuntimeEnvironment.getApplication()
        val metadataCache = AppMetadataCache(app)
        val thumbnailCache = ThumbnailCache(ThumbnailCache.MAX_ENTRIES)
        val hud = HudOverlayController(
            context = app,
            metadataCache = metadataCache,
            thumbnailCache = thumbnailCache,
            onCardClicked = {},
            onOutsideTapped = {}
        )
        assertFalse(hud.isVisible())
    }

    @Test
    fun migratesLegacyMaxAppsCapToForty() {
        val app = RuntimeEnvironment.getApplication()
        val rawPrefs = app.getSharedPreferences(SnapSwitchPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        rawPrefs.edit()
            .clear()
            .putInt(SnapSwitchPrefs.KEY_MAX_APPS, 6)
            .commit()

        val prefs = SnapSwitchPrefs(app)
        assertEquals(SnapSwitchPrefs.DEFAULT_MAX_APPS, prefs.maxApps)
        assertEquals(
            SnapSwitchPrefs.CURRENT_SCHEMA_VERSION,
            rawPrefs.getInt(SnapSwitchPrefs.KEY_SCHEMA_VERSION, 0)
        )
    }

    @Test
    fun showsPagedHudWithNineAppsAndHotUpdatesThumbnail() {
        val app = RuntimeEnvironment.getApplication()
        val metadataCache = AppMetadataCache(app)
        val thumbnailCache = ThumbnailCache(ThumbnailCache.MAX_ENTRIES)
        val hud = HudOverlayController(
            context = app,
            metadataCache = metadataCache,
            thumbnailCache = thumbnailCache,
            onCardClicked = {},
            onOutsideTapped = {}
        )

        val tasks = (1..9).map { idx ->
            RecentTaskInfo(
                taskId = 100 + idx,
                packageName = "com.example.app$idx",
                componentName = "com.example.app$idx/.MainActivity"
            )
        }

        hud.show(tasks, selectedIndex = 1, thumbnailsEnabled = true)
        assertTrue(hud.isVisible())
        val summary = hud.getPaginationSummary()
        assertTrue("Expected activeCount=9 in $summary", summary.contains("activeCount=9"))
        assertTrue("Expected multiple pages in $summary", !summary.contains("totalPages=1"))

        hud.updateSelection(6)
        val bitmap = Bitmap.createBitmap(64, 40, Bitmap.Config.RGB_565)
        hud.updateCardThumbnail("com.example.app7", bitmap, animateCrossfade = true)
        hud.hide()
        assertFalse(hud.isVisible())
        hud.detach()
    }

    @Test
    fun accessibilityConfigDeclaresKeyFilteringCapability() {
        val app = RuntimeEnvironment.getApplication()
        val parser = app.resources.getXml(com.snapswitch.R.xml.snapswitch_accessibility_config)
        var foundRoot = false
        var canFilterKeys = false
        var canRetrieveWindow = true
        var canTakeScreenshot = false
        var eventType = parser.eventType
        while (eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (eventType == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "accessibility-service") {
                foundRoot = true
                val ns = "http://schemas.android.com/apk/res/android"
                canFilterKeys = parser.getAttributeBooleanValue(ns, "canRequestFilterKeyEvents", false)
                canRetrieveWindow = parser.getAttributeBooleanValue(ns, "canRetrieveWindowContent", true)
                canTakeScreenshot = parser.getAttributeBooleanValue(ns, "canTakeScreenshot", false)
                break
            }
            eventType = parser.next()
        }
        assertTrue("accessibility-service root tag missing", foundRoot)
        assertTrue("canRequestFilterKeyEvents MUST be true for onKeyEvent()", canFilterKeys)
        assertFalse("canRetrieveWindowContent MUST be false for zero lag", canRetrieveWindow)
        assertTrue("canTakeScreenshot MUST be true for preview thumbnails", canTakeScreenshot)
    }
}
