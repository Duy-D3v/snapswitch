package com.snapswitch.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.hardware.HardwareBuffer
import android.os.SystemClock
import android.util.LruCache
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Low-RAM tiered thumbnail cache:
 * - Up to 24 entries, max 480x300 RGB_565 (~4–6 MB max RAM)
 * - Dual lookup by taskId first, then canonical packageName
 * - Deliberately omits recycle() in entryRemoved() so ART reclaims evicted bitmaps safely
 *   without causing Canvas recycled-bitmap crashes during live HUD hot-updates.
 */
class ThumbnailCache(val maxEntries: Int = MAX_ENTRIES) {

    enum class ThumbSource {
        SNAPSHOT,
        SCREENSHOT
    }

    data class EntryMeta(
        val source: ThumbSource,
        val updatedAtMs: Long
    )

    private val cache = object : LruCache<String, Bitmap>(maxEntries) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    private val taskIdToPackage = ConcurrentHashMap<Int, String>()
    private val entryMeta = ConcurrentHashMap<String, EntryMeta>()

    fun get(taskId: Int, packageName: String): Bitmap? {
        if (taskId > 0) {
            val mappedPkg = taskIdToPackage[taskId]
            if (!mappedPkg.isNullOrBlank()) {
                val bmp = cache.get(mappedPkg)
                if (bmp != null && !bmp.isRecycled) return bmp
            }
        }
        return get(packageName)
    }

    fun get(packageName: String): Bitmap? {
        if (packageName.isBlank()) return null
        val bmp = cache.get(packageName)
        return if (bmp != null && !bmp.isRecycled) bmp else null
    }

    fun put(
        taskId: Int,
        packageName: String,
        bitmap: Bitmap,
        source: ThumbSource
    ) {
        if (packageName.isBlank() || bitmap.isRecycled) return
        if (taskId > 0) {
            taskIdToPackage[taskId] = packageName
        }
        entryMeta[packageName] = EntryMeta(source = source, updatedAtMs = SystemClock.elapsedRealtime())
        cache.put(packageName, bitmap)
    }

    fun put(packageName: String, bitmap: Bitmap) {
        put(taskId = -1, packageName = packageName, bitmap = bitmap, source = ThumbSource.SCREENSHOT)
    }

    fun getSource(packageName: String): ThumbSource? = entryMeta[packageName]?.source

    fun getSource(taskId: Int, packageName: String): ThumbSource? {
        if (taskId > 0) {
            val mapped = taskIdToPackage[taskId]
            if (!mapped.isNullOrBlank()) {
                entryMeta[mapped]?.source?.let { return it }
            }
        }
        return entryMeta[packageName]?.source
    }

    fun isFresh(packageName: String, maxAgeMs: Long): Boolean {
        val meta = entryMeta[packageName] ?: return false
        val bmp = get(packageName) ?: return false
        if (bmp.isRecycled) return false
        return (SystemClock.elapsedRealtime() - meta.updatedAtMs) <= maxAgeMs
    }

    /**
     * Returns true ONLY when the cached entry is a fresh system TaskSnapshot.
     * Ensures a Tier-2 screenshot never blocks a real TaskSnapshot from overwriting it.
     */
    fun isFreshSnapshot(packageName: String, maxAgeMs: Long): Boolean {
        val meta = entryMeta[packageName] ?: return false
        if (meta.source != ThumbSource.SNAPSHOT) return false
        val bmp = get(packageName) ?: return false
        if (bmp.isRecycled) return false
        return (SystemClock.elapsedRealtime() - meta.updatedAtMs) <= maxAgeMs
    }

    /**
     * Evicts cached bitmap and metadata for a single closed app.
     */
    fun remove(packageName: String) {
        if (packageName.isBlank()) return
        cache.remove(packageName)
        entryMeta.remove(packageName)
        taskIdToPackage.entries.removeIf { (_, pkg) -> pkg == packageName }
    }

    /**
     * Purges cached thumbnails and metadata for packages no longer in the active recents list.
     */
    fun retainPackages(activePackages: Set<String>) {
        val keys = cache.snapshot().keys
        for (key in keys) {
            if (key !in activePackages) {
                cache.remove(key)
            }
        }
        entryMeta.keys.retainAll(activePackages)
        taskIdToPackage.entries.removeIf { (_, pkg) -> pkg !in activePackages }
    }

    fun trimToSize(maxSize: Int) {
        val target = maxSize.coerceAtLeast(0)
        cache.trimToSize(target)
        val remainingKeys = cache.snapshot().keys
        entryMeta.keys.retainAll(remainingKeys)
        taskIdToPackage.entries.removeIf { (_, pkg) -> pkg !in remainingKeys }
    }

    fun evictAll() {
        taskIdToPackage.clear()
        entryMeta.clear()
        cache.evictAll()
    }

    fun size(): Int = cache.size()

    fun approximateByteCount(): Int {
        var total = 0
        for ((_, bmp) in cache.snapshot()) {
            if (!bmp.isRecycled) {
                total += bmp.allocationByteCount
            }
        }
        return total
    }

    companion object {
        const val MAX_ENTRIES = 24
        const val MAX_WIDTH = 480
        const val MAX_HEIGHT = 300

        private const val DEFAULT_TINT_TOP = 0xFF232834.toInt()
        private const val DEFAULT_TINT_BOTTOM = 0xFF151820.toInt()

        fun decodeCompressedBytes(bytes: ByteArray): Bitmap? {
            if (bytes.isEmpty()) return null
            return try {
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * Safely extracts a downscaled RGB_565 thumbnail from a ScreenshotResult's HardwareBuffer,
         * immediately closing the HardwareBuffer and recycling all intermediate bitmaps.
         */
        fun decodeAndDownscale(
            hardwareBuffer: HardwareBuffer,
            colorSpace: ColorSpace?
        ): Bitmap? {
            var hwBitmap: Bitmap? = null
            var swBitmap: Bitmap? = null
            try {
                hwBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace) ?: return null
                swBitmap = hwBitmap.copy(Bitmap.Config.RGB_565, false)
                    ?: hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                    ?: return null
                return downscaleToRgb565(swBitmap, MAX_WIDTH, MAX_HEIGHT)
            } catch (_: Throwable) {
                return null
            } finally {
                if (swBitmap != null && !swBitmap.isRecycled) {
                    swBitmap.recycle()
                }
                if (hwBitmap != null && !hwBitmap.isRecycled) {
                    hwBitmap.recycle()
                }
                try {
                    hardwareBuffer.close()
                } catch (_: Throwable) {
                }
            }
        }

        fun downscaleToRgb565(
            source: Bitmap,
            maxWidth: Int = MAX_WIDTH,
            maxHeight: Int = MAX_HEIGHT
        ): Bitmap {
            val srcW = source.width.coerceAtLeast(1)
            val srcH = source.height.coerceAtLeast(1)
            val scale = min(
                min(maxWidth.toFloat() / srcW.toFloat(), maxHeight.toFloat() / srcH.toFloat()),
                1.0f
            )
            val dstW = (srcW * scale).roundToInt().coerceAtLeast(1)
            val dstH = (srcH * scale).roundToInt().coerceAtLeast(1)

            val output = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.RGB_565)
            val canvas = Canvas(output)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
            canvas.drawBitmap(
                source,
                Rect(0, 0, srcW, srcH),
                Rect(0, 0, dstW, dstH),
                paint
            )
            return output
        }

        /**
         * Renders an app icon into a tiny temporary 16x16 bitmap to derive a sleek dark
         * top/bottom gradient for Tier-3 placeholder cards.
         */
        fun extractDominantTintColors(drawable: Drawable?): Pair<Int, Int> {
            if (drawable == null) return DEFAULT_TINT_TOP to DEFAULT_TINT_BOTTOM
            var bmp: Bitmap? = null
            return try {
                val size = 16
                bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                val oldBounds = Rect(drawable.bounds)
                drawable.setBounds(0, 0, size, size)
                drawable.draw(canvas)
                drawable.bounds = oldBounds

                var rSum = 0L
                var gSum = 0L
                var bSum = 0L
                var count = 0L
                val pixels = IntArray(size * size)
                bmp.getPixels(pixels, 0, size, 0, 0, size, size)

                for (px in pixels) {
                    val a = Color.alpha(px)
                    if (a < 128) continue
                    val r = Color.red(px)
                    val g = Color.green(px)
                    val b = Color.blue(px)
                    // Prefer chromatic pixels over pure black/white backgrounds
                    val maxC = maxOf(r, g, b)
                    val minC = minOf(r, g, b)
                    val sat = maxC - minC
                    val weight = if (sat > 24) 3L else 1L
                    rSum += r * weight
                    gSum += g * weight
                    bSum += b * weight
                    count += weight
                }

                if (count == 0L) {
                    DEFAULT_TINT_TOP to DEFAULT_TINT_BOTTOM
                } else {
                    val avgR = (rSum / count).toInt()
                    val avgG = (gSum / count).toInt()
                    val avgB = (bSum / count).toInt()
                    // Blend gently into dark slate tones for a cohesive glassmorphic look
                    val top = blendRgb(DEFAULT_TINT_TOP, Color.rgb(avgR, avgG, avgB), 0.34f)
                    val bottom = blendRgb(DEFAULT_TINT_BOTTOM, Color.rgb(avgR, avgG, avgB), 0.16f)
                    top to bottom
                }
            } catch (_: Throwable) {
                DEFAULT_TINT_TOP to DEFAULT_TINT_BOTTOM
            } finally {
                if (bmp != null && !bmp.isRecycled) {
                    bmp.recycle()
                }
            }
        }

        private fun blendRgb(base: Int, accent: Int, factor: Float): Int {
            val inv = 1f - factor
            val r = (Color.red(base) * inv + Color.red(accent) * factor).roundToInt().coerceIn(0, 255)
            val g = (Color.green(base) * inv + Color.green(accent) * factor).roundToInt().coerceIn(0, 255)
            val b = (Color.blue(base) * inv + Color.blue(accent) * factor).roundToInt().coerceIn(0, 255)
            return Color.rgb(r, g, b)
        }
    }
}
