package com.snapswitch.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.util.LruCache
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Ultra-low-RAM thumbnail cache:
 * - Max 10 entries
 * - Max 320x200 pixels in RGB_565 (~128 KB max per entry => < 1.3 MB total RAM)
 */
class ThumbnailCache(maxEntries: Int = MAX_ENTRIES) {

    private val cache = object : LruCache<String, Bitmap>(maxEntries) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1

        override fun entryRemoved(
            evicted: Boolean,
            key: String,
            oldValue: Bitmap,
            newValue: Bitmap?
        ) {
            if (oldValue !== newValue && !oldValue.isRecycled) {
                oldValue.recycle()
            }
        }
    }

    fun get(packageName: String): Bitmap? {
        val bmp = cache.get(packageName)
        return if (bmp != null && !bmp.isRecycled) bmp else null
    }

    fun put(packageName: String, bitmap: Bitmap) {
        if (packageName.isBlank() || bitmap.isRecycled) return
        cache.put(packageName, bitmap)
    }

    fun evictAll() {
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
        const val MAX_ENTRIES = 10
        const val MAX_WIDTH = 320
        const val MAX_HEIGHT = 200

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
                // Copy hardware bitmap to software bitmap so Canvas can draw & downscale cleanly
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
    }
}
