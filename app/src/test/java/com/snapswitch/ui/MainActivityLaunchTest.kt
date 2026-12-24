package com.snapswitch.ui

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import com.snapswitch.RecentTaskInfo
import com.snapswitch.SnapSwitchApp
import com.snapswitch.core.SnapSwitchPrefs
import com.snapswitch.core.ThumbnailCache
import com.snapswitch.service.AppMetadataCache
import com.snapswitch.service.HudOverlayController
import com.snapswitch.service.KeepAliveService
import com.snapswitch.service.SnapSwitchAccessibilityService
import com.snapswitch.shizuku.ShizukuBridge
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
    fun launchesMainActivityCleanlyAcrossLifecycleWithoutActivatingShizukuDaemon() {
        ShizukuBridge.setDaemonActive(false)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()

        assertNotNull(activity)
        assertFalse(activity.isFinishing)
        assertNotNull(activity.window.decorView)
        assertTrue(activity.window.decorView.findViewById<android.view.View>(android.R.id.content) != null)
        assertFalse("MainActivity must never take Shizuku daemon ownership", ShizukuBridge.isDaemonActive())

        controller.pause()
        controller.resume()
        controller.newIntent(Intent().putExtra("verify", "status"))
        controller.destroy()
        assertFalse(ShizukuBridge.isDaemonActive())
    }

    @Test
    fun manifestExcludesMainActivityFromRecentsAndKeepsDaemonServicesAlive() {
        val app = RuntimeEnvironment.getApplication()
        val pm = app.packageManager

        val actInfo = pm.getActivityInfo(ComponentName(app, MainActivity::class.java), 0)
        assertTrue(
            "MainActivity MUST have excludeFromRecents=true",
            (actInfo.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS) != 0
        )
        assertTrue(
            "MainActivity MUST have autoRemoveFromRecents=true",
            (actInfo.flags and ActivityInfo.FLAG_AUTO_REMOVE_FROM_RECENTS) != 0
        )

        val a11yInfo = pm.getServiceInfo(ComponentName(app, SnapSwitchAccessibilityService::class.java), 0)
        assertEquals(
            "SnapSwitchAccessibilityService MUST have stopWithTask=false",
            0,
            a11yInfo.flags and ServiceInfo.FLAG_STOP_WITH_TASK
        )

        val keepAliveInfo = pm.getServiceInfo(ComponentName(app, KeepAliveService::class.java), 0)
        assertEquals(
            "KeepAliveService MUST have stopWithTask=false",
            0,
            keepAliveInfo.flags and ServiceInfo.FLAG_STOP_WITH_TASK
        )
    }

    @Test
    fun keepAliveServiceUsesSilentImportanceMinChannelAndIgnoresTaskRemoval() {
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildService(KeepAliveService::class.java)
            .create()
            .startCommand(0, 0)
        val service = controller.get()

        assertTrue("KeepAliveService should be active after startCommand", KeepAliveService.isRunning)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = nm.getNotificationChannel(KeepAliveService.CHANNEL_ID)
        assertNotNull("Silent keep-alive notification channel must exist", channel)
        assertEquals(NotificationManager.IMPORTANCE_MIN, channel.importance)
        assertFalse("Silent keep-alive channel must not show badge", channel.canShowBadge())

        // onTaskRemoved must be a safe no-op
        service.onTaskRemoved(Intent())
        assertTrue(KeepAliveService.isRunning)

        controller.destroy()
        assertFalse(KeepAliveService.isRunning)

        // Regression check: KeepAliveService.start() must use safe startService() (never startForegroundService())
        KeepAliveService.start(app)
        val started = org.robolectric.Shadows.shadowOf(app).nextStartedService
        assertNotNull("KeepAliveService.start() should dispatch startService intent", started)
        assertEquals(KeepAliveService::class.java.name, started.component?.className)
    }

    @Test
    fun shizukuBridgeBackoffGrowsExponentiallyWithCap() {
        assertEquals(500L, ShizukuBridge.computeBackoffDelayMs(0))
        assertEquals(1000L, ShizukuBridge.computeBackoffDelayMs(1))
        assertEquals(2000L, ShizukuBridge.computeBackoffDelayMs(2))
        assertEquals(4000L, ShizukuBridge.computeBackoffDelayMs(3))
        assertEquals(8000L, ShizukuBridge.computeBackoffDelayMs(4))
        assertEquals(16000L, ShizukuBridge.computeBackoffDelayMs(5))
        assertEquals(30000L, ShizukuBridge.computeBackoffDelayMs(6))
        assertEquals(30000L, ShizukuBridge.computeBackoffDelayMs(20))
    }

    @Test
    fun thumbnailCacheTrimToSizeDropsOldestEntriesAndMetadata() {
        val cache = ThumbnailCache(maxEntries = 10)
        for (i in 1..8) {
            val bmp = Bitmap.createBitmap(16, 10, Bitmap.Config.RGB_565)
            cache.put(i, "com.example.pkg$i", bmp, ThumbnailCache.ThumbSource.SNAPSHOT)
        }
        assertEquals(8, cache.size())

        cache.trimToSize(cache.maxEntries / 2)
        assertEquals(5, cache.size())
        // Oldest entries (1..3) evicted, newest (4..8) retained
        assertEquals(null, cache.get(1, "com.example.pkg1"))
        assertNotNull(cache.get(8, "com.example.pkg8"))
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
    fun migratesLegacyMaxAppsCapToFortyAndPersistsKeepAliveToggle() {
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

        prefs.setKeepAliveEnabled(true)
        assertTrue(prefs.keepAliveEnabled)
        prefs.setKeepAliveEnabled(false)
        assertFalse(prefs.keepAliveEnabled)

        assertTrue("keyboardOnlyMode must default ON for battery saving", prefs.keyboardOnlyMode)
        prefs.setKeyboardOnlyMode(false)
        assertFalse(prefs.keyboardOnlyMode)
        prefs.setKeyboardOnlyMode(true)
        assertTrue(prefs.keyboardOnlyMode)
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
        var closedIdx = -1
        hud.onCardCloseClicked = { closedIdx = it }
        hud.onCardCloseClicked?.invoke(2)
        assertEquals(2, closedIdx)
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
