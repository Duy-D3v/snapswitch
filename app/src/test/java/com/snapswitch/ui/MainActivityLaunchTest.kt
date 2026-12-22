package com.snapswitch.ui

import android.content.Intent
import com.snapswitch.SnapSwitchApp
import com.snapswitch.core.ThumbnailCache
import com.snapswitch.service.AppMetadataCache
import com.snapswitch.service.HudOverlayController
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
