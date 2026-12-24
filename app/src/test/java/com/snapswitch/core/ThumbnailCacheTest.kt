package com.snapswitch.core

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThumbnailCacheTest {

    @Test
    fun snapshotAlwaysSupersedesScreenshotAndIsFreshSnapshotChecksSource() {
        val cache = ThumbnailCache(maxEntries = 8)
        val shotBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.RGB_565)
        val snapBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.RGB_565)

        cache.put(
            taskId = 101,
            packageName = "com.miui.gallery",
            bitmap = shotBmp,
            source = ThumbnailCache.ThumbSource.SCREENSHOT
        )

        assertTrue(cache.isFresh("com.miui.gallery", 10_000L))
        assertFalse(cache.isFreshSnapshot("com.miui.gallery", 10_000L))
        assertEquals(
            ThumbnailCache.ThumbSource.SCREENSHOT,
            cache.getSource(101, "com.miui.gallery")
        )

        cache.put(
            taskId = 101,
            packageName = "com.miui.gallery",
            bitmap = snapBmp,
            source = ThumbnailCache.ThumbSource.SNAPSHOT
        )

        assertTrue(cache.isFreshSnapshot("com.miui.gallery", 10_000L))
        assertEquals(
            ThumbnailCache.ThumbSource.SNAPSHOT,
            cache.getSource(101, "com.miui.gallery")
        )
        assertEquals(snapBmp, cache.get(101, "com.miui.gallery"))
    }

    @Test
    fun retainPackagesPurgesClosedAppsAndKeepsActiveOnes() {
        val cache = ThumbnailCache(maxEntries = 8)
        val bmpA = Bitmap.createBitmap(16, 16, Bitmap.Config.RGB_565)
        val bmpB = Bitmap.createBitmap(16, 16, Bitmap.Config.RGB_565)

        cache.put(1, "com.app.active", bmpA, ThumbnailCache.ThumbSource.SNAPSHOT)
        cache.put(2, "com.app.closed", bmpB, ThumbnailCache.ThumbSource.SCREENSHOT)
        assertEquals(2, cache.size())

        cache.retainPackages(setOf("com.app.active"))

        assertEquals(1, cache.size())
        assertNotNull(cache.get(1, "com.app.active"))
        assertNull(cache.get(2, "com.app.closed"))
        assertNull(cache.getSource(2, "com.app.closed"))
    }

    @Test
    fun removeEvictsSingleClosedAppAndMetadata() {
        val cache = ThumbnailCache(maxEntries = 8)
        val bmpA = Bitmap.createBitmap(16, 16, Bitmap.Config.RGB_565)
        val bmpB = Bitmap.createBitmap(16, 16, Bitmap.Config.RGB_565)

        cache.put(10, "com.app.keep", bmpA, ThumbnailCache.ThumbSource.SNAPSHOT)
        cache.put(20, "com.app.close", bmpB, ThumbnailCache.ThumbSource.SNAPSHOT)

        cache.remove("com.app.close")

        assertEquals(1, cache.size())
        assertNotNull(cache.get(10, "com.app.keep"))
        assertNull(cache.get(20, "com.app.close"))
        assertNull(cache.getSource(20, "com.app.close"))
    }

    @Test
    fun persistsToDiskReloadsIntoFreshCacheAndCleansUpOnRemove() {
        val dir = Files.createTempDirectory("snapswitch-thumbs-test").toFile()
        try {
            val cache1 = ThumbnailCache(maxEntries = 8)
            cache1.attachDiskCache(dir)
            val bmp = Bitmap.createBitmap(24, 16, Bitmap.Config.RGB_565)
            cache1.persistToDisk("com.example.chrome", bmp)

            val expectedFile = dir.resolve("com.example.chrome.jpg")
            assertTrue("Persisted thumbnail file must exist", expectedFile.isFile)

            // Reload into a brand-new ThumbnailCache instance (simulates app restart/update)
            val cache2 = ThumbnailCache(maxEntries = 8)
            cache2.attachDiskCache(dir)
            val reloaded = cache2.loadFromDiskIfPresent(55, "com.example.chrome")
            assertNotNull("Expected reloaded thumbnail from disk", reloaded)
            assertEquals(1, cache2.size())

            // Removing deletes both RAM and disk copy
            cache2.remove("com.example.chrome")
            assertFalse("Disk file must be deleted on remove()", expectedFile.exists())

            // Re-persisting right after remove writes cleanly again (throttle cleared on remove)
            cache2.persistToDisk("com.example.chrome", bmp)
            assertTrue("Disk file must be recreated after remove()", expectedFile.isFile)
            val firstMod = expectedFile.lastModified()
            // Immediate second non-forced persist is throttled (no unnecessary flash write)
            cache2.persistToDisk("com.example.chrome", bmp, force = false)
            assertEquals(firstMod, expectedFile.lastModified())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun computeTargetDimensionsClampsAllAspectRatiosAndEdgeInputs() {
        // Landscape larger than max
        assertEquals(480 to 270, ThumbnailCache.computeTargetDimensions(1920, 1080, 480, 300))
        // Default max bounds match MAX_WIDTH x MAX_HEIGHT
        assertEquals(
            ThumbnailCache.MAX_WIDTH to 270,
            ThumbnailCache.computeTargetDimensions(1920, 1080)
        )
        // Portrait larger than max
        assertEquals(169 to 300, ThumbnailCache.computeTargetDimensions(1080, 1920, 480, 300))
        // Smaller than max (never upscales)
        assertEquals(200 to 120, ThumbnailCache.computeTargetDimensions(200, 120, 480, 300))
        // Exact max dimensions
        assertEquals(480 to 300, ThumbnailCache.computeTargetDimensions(480, 300, 480, 300))
        // Square larger than max
        assertEquals(300 to 300, ThumbnailCache.computeTargetDimensions(1000, 1000, 480, 300))
        // Square smaller than max
        assertEquals(200 to 200, ThumbnailCache.computeTargetDimensions(200, 200, 480, 300))
        // Zero and negative source dimensions
        assertEquals(1 to 1, ThumbnailCache.computeTargetDimensions(0, 0, 480, 300))
        assertEquals(1 to 1, ThumbnailCache.computeTargetDimensions(-50, -100, 480, 300))
        assertEquals(1 to 300, ThumbnailCache.computeTargetDimensions(0, 1000, 480, 300))
        // Zero and negative max bounds
        assertEquals(1 to 1, ThumbnailCache.computeTargetDimensions(1920, 1080, 0, 300))
        assertEquals(1 to 1, ThumbnailCache.computeTargetDimensions(1920, 1080, -10, -20))
    }

    @Test
    fun releaseGpuResourcesIsIdempotent() {
        ThumbnailCache.releaseGpuResources()
        ThumbnailCache.releaseGpuResources()
    }

    @Test
    fun attachDiskCachePurgesLegacyDirectorySafely() {
        val root = Files.createTempDirectory("snapswitch-thumbs-migrate").toFile()
        try {
            val legacyDir = root.resolve("thumbs").apply { mkdirs() }
            val poisonedFile = legacyDir.resolve("com.google.android.googlequicksearchbox.jpg")
            poisonedFile.writeBytes(byteArrayOf(1, 2, 3))
            assertTrue(poisonedFile.exists())

            val newDir = root.resolve("thumbs_v2")
            val cache = ThumbnailCache(maxEntries = 8)
            cache.attachDiskCache(newDir, legacyDirToPurge = legacyDir)

            assertFalse("Legacy directory must be purged", legacyDir.exists())
            assertTrue("New cache directory must be created", newDir.isDirectory)

            // Same directory must never delete itself
            val keepFile = newDir.resolve("com.example.keep.jpg").apply { writeBytes(byteArrayOf(4, 5)) }
            cache.attachDiskCache(newDir, legacyDirToPurge = newDir)
            assertTrue("Passing same dir must keep files intact", keepFile.isFile)

            // Missing legacy directory must not throw
            cache.attachDiskCache(newDir, legacyDirToPurge = root.resolve("missing"))
            assertTrue(keepFile.isFile)
        } finally {
            root.deleteRecursively()
        }
    }
}
