package com.snapswitch.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderNode
import android.graphics.drawable.Drawable
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.SystemClock
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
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
    private val lastDiskPersistAt = ConcurrentHashMap<String, Long>()

    @Volatile
    private var diskCacheDir: File? = null

    fun attachDiskCache(dir: File) {
        try {
            if (!dir.exists()) dir.mkdirs()
            diskCacheDir = if (dir.isDirectory) dir else null
        } catch (_: Throwable) {
            diskCacheDir = null
        }
    }

    fun persistToDisk(packageName: String, bitmap: Bitmap, force: Boolean = false) {
        val dir = diskCacheDir ?: return
        if (packageName.isBlank() || bitmap.isRecycled) return
        val file = diskFileFor(dir, packageName)
        val now = SystemClock.elapsedRealtime()
        if (!force && file.isFile) {
            val prev = lastDiskPersistAt[packageName] ?: 0L
            if (prev > 0L && (now - prev) < DISK_PERSIST_MIN_INTERVAL_MS) return
        }
        val tmpFile = File(dir, "${file.name}.tmp")
        try {
            FileOutputStream(tmpFile).use { out ->
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, DISK_JPEG_QUALITY, out)) {
                    out.flush()
                } else {
                    tmpFile.delete()
                    return
                }
            }
            if (!tmpFile.renameTo(file)) {
                tmpFile.copyTo(file, overwrite = true)
                tmpFile.delete()
            }
            lastDiskPersistAt[packageName] = now
        } catch (_: Throwable) {
            try {
                tmpFile.delete()
            } catch (_: Throwable) {
            }
        }
    }

    fun loadFromDiskIfPresent(taskId: Int, packageName: String): Bitmap? {
        get(taskId, packageName)?.let { return it }
        val dir = diskCacheDir ?: return null
        if (packageName.isBlank()) return null
        val file = diskFileFor(dir, packageName)
        if (!file.isFile || file.length() <= 0L) return null
        val bmp = try {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (_: Throwable) {
            null
        } ?: return null
        put(taskId, packageName, bmp, ThumbSource.SCREENSHOT)
        return bmp
    }

    private fun deleteDiskFile(packageName: String) {
        val dir = diskCacheDir ?: return
        if (packageName.isBlank()) return
        try {
            val f = diskFileFor(dir, packageName)
            if (f.exists()) f.delete()
        } catch (_: Throwable) {
        }
    }

    private fun diskFileFor(dir: File, packageName: String): File {
        val safe = packageName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(dir, "$safe.jpg")
    }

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
        lastDiskPersistAt.remove(packageName)
        taskIdToPackage.entries.removeIf { (_, pkg) -> pkg == packageName }
        deleteDiskFile(packageName)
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
        lastDiskPersistAt.keys.retainAll(activePackages)
        taskIdToPackage.entries.removeIf { (_, pkg) -> pkg !in activePackages }
        val dir = diskCacheDir
        if (dir != null && dir.isDirectory) {
            val allowedNames = activePackages.mapTo(HashSet(activePackages.size * 2)) {
                diskFileFor(dir, it).name
            }
            try {
                dir.listFiles()?.forEach { file ->
                    if (file.isFile && file.name !in allowedNames) {
                        file.delete()
                    }
                }
            } catch (_: Throwable) {
            }
        }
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
        lastDiskPersistAt.clear()
        cache.evictAll()
        val dir = diskCacheDir
        if (dir != null && dir.isDirectory) {
            try {
                dir.listFiles()?.forEach { if (it.isFile) it.delete() }
            } catch (_: Throwable) {
            }
        }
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
        private const val DISK_JPEG_QUALITY = 78
        const val DISK_PERSIST_MIN_INTERVAL_MS = 10_000L
        private val THUMB_PAINT = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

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
                if (hardwareBuffer.isClosed || hardwareBuffer.width <= 0 || hardwareBuffer.height <= 0) {
                    return null
                }
                hwBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                    ?: (if (colorSpace != null) Bitmap.wrapHardwareBuffer(hardwareBuffer, null) else null)
                    ?: Bitmap.wrapHardwareBuffer(hardwareBuffer, ColorSpace.get(ColorSpace.Named.SRGB))
                    ?: return null
                swBitmap = hwBitmap.copy(Bitmap.Config.RGB_565, false)
                    ?: hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                if (swBitmap != null) {
                    return downscaleToRgb565(swBitmap, MAX_WIDTH, MAX_HEIGHT)
                }
                // Fallback for GPU-only UBWC TaskSnapshot buffers (Qualcomm Adreno / HyperOS)
                return renderHardwareBitmapToRgb565(hwBitmap, MAX_WIDTH, MAX_HEIGHT)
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

        private fun renderHardwareBitmapToRgb565(
            hwBitmap: Bitmap,
            maxWidth: Int,
            maxHeight: Int
        ): Bitmap? {
            val srcW = hwBitmap.width.coerceAtLeast(1)
            val srcH = hwBitmap.height.coerceAtLeast(1)
            val scale = min(
                min(maxWidth.toFloat() / srcW.toFloat(), maxHeight.toFloat() / srcH.toFloat()),
                1.0f
            )
            val dstW = (srcW * scale).roundToInt().coerceAtLeast(1)
            val dstH = (srcH * scale).roundToInt().coerceAtLeast(1)

            var reader: ImageReader? = null
            var renderer: HardwareRenderer? = null
            var image: android.media.Image? = null
            var tempBmp: Bitmap? = null
            return try {
                reader = ImageReader.newInstance(
                    dstW,
                    dstH,
                    PixelFormat.RGBA_8888,
                    1,
                    HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_CPU_READ_OFTEN
                )
                renderer = HardwareRenderer().apply {
                    setSurface(reader.surface)
                }
                val node = RenderNode("SnapSwitchThumbReadback").apply {
                    setPosition(0, 0, dstW, dstH)
                    val canvas = beginRecording(dstW, dstH)
                    canvas.drawBitmap(
                        hwBitmap,
                        Rect(0, 0, srcW, srcH),
                        Rect(0, 0, dstW, dstH),
                        Paint(Paint.FILTER_BITMAP_FLAG)
                    )
                    endRecording()
                }
                renderer.setContentRoot(node)
                renderer.createRenderRequest()
                    .setWaitForPresent(true)
                    .syncAndDraw()

                image = reader.acquireLatestImage() ?: return null
                val plane = image.planes.firstOrNull() ?: return null
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride.coerceAtLeast(4)
                val paddedW = (rowStride / pixelStride).coerceAtLeast(dstW)
                tempBmp = Bitmap.createBitmap(paddedW, dstH, Bitmap.Config.ARGB_8888)
                plane.buffer.rewind()
                tempBmp.copyPixelsFromBuffer(plane.buffer)
                val output = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.RGB_565)
                val canvas = Canvas(output)
                canvas.drawBitmap(tempBmp, Rect(0, 0, dstW, dstH), Rect(0, 0, dstW, dstH), THUMB_PAINT)
                output
            } catch (_: Throwable) {
                null
            } finally {
                if (tempBmp != null && !tempBmp.isRecycled) tempBmp.recycle()
                try {
                    image?.close()
                } catch (_: Throwable) {
                }
                try {
                    renderer?.destroy()
                } catch (_: Throwable) {
                }
                try {
                    reader?.close()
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
            canvas.drawBitmap(
                source,
                Rect(0, 0, srcW, srcH),
                Rect(0, 0, dstW, dstH),
                THUMB_PAINT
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
