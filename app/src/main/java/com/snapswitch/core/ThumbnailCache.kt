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
import android.media.Image
import android.media.ImageReader
import android.os.SystemClock
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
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

    fun attachDiskCache(dir: File, legacyDirToPurge: File? = null) {
        if (legacyDirToPurge != null) {
            try {
                val isSame = legacyDirToPurge.absolutePath == dir.absolutePath ||
                    try {
                        legacyDirToPurge.canonicalPath == dir.canonicalPath
                    } catch (_: Throwable) {
                        false
                    }
                if (!isSame && legacyDirToPurge.exists()) {
                    legacyDirToPurge.deleteRecursively()
                }
            } catch (_: Throwable) {
            }
        }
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

        // Guarded by gpuLock so concurrent snapshot workers share one GPU renderer & ImageReader.
        private val gpuLock = Any()
        private var gpuRenderer: HardwareRenderer? = null
        private var gpuReader: ImageReader? = null
        private var gpuRenderNode: RenderNode? = null
        private var gpuWidth: Int = 0
        private var gpuHeight: Int = 0
        private var gpuScratchArgb: Bitmap? = null

        /**
         * Computes aspect-preserving target dimensions clamped within [maxWidth] x [maxHeight]
         * without upscaling smaller sources. Zero/negative inputs are clamped safely to >= 1.
         */
        fun computeTargetDimensions(
            srcWidth: Int,
            srcHeight: Int,
            maxWidth: Int = MAX_WIDTH,
            maxHeight: Int = MAX_HEIGHT
        ): Pair<Int, Int> {
            val safeSrcW = srcWidth.coerceAtLeast(1)
            val safeSrcH = srcHeight.coerceAtLeast(1)
            val safeMaxW = maxWidth.coerceAtLeast(1)
            val safeMaxH = maxHeight.coerceAtLeast(1)
            val scale = min(
                min(safeMaxW.toFloat() / safeSrcW.toFloat(), safeMaxH.toFloat() / safeSrcH.toFloat()),
                1.0f
            )
            val dstW = (safeSrcW * scale).roundToInt().coerceIn(1, safeMaxW)
            val dstH = (safeSrcH * scale).roundToInt().coerceIn(1, safeMaxH)
            return dstW to dstH
        }

        /**
         * Releases the lazily-allocated shared GPU downscaler resources.
         * Thread-safe and idempotent.
         */
        fun releaseGpuResources() {
            synchronized(gpuLock) {
                releaseGpuResourcesLocked()
            }
        }

        private fun releaseGpuResourcesLocked() {
            try {
                gpuRenderNode?.discardDisplayList()
            } catch (_: Throwable) {
            }
            try {
                gpuRenderer?.setSurface(null)
            } catch (_: Throwable) {
            }
            try {
                gpuRenderer?.destroy()
            } catch (_: Throwable) {
            }
            try {
                gpuReader?.close()
            } catch (_: Throwable) {
            }
            gpuRenderer = null
            gpuReader = null
            gpuRenderNode = null
            gpuWidth = 0
            gpuHeight = 0
            recycleScratchLocked()
        }

        private fun recycleScratchLocked() {
            val scratch = gpuScratchArgb
            gpuScratchArgb = null
            if (scratch != null && !scratch.isRecycled) {
                try {
                    scratch.recycle()
                } catch (_: Throwable) {
                }
            }
        }

        private fun ensureScratchArgbLocked(width: Int, height: Int): Bitmap {
            val existing = gpuScratchArgb
            if (existing != null && !existing.isRecycled && existing.width == width && existing.height == height) {
                return existing
            }
            recycleScratchLocked()
            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                gpuScratchArgb = it
            }
        }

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
         * Safely extracts a downscaled RGB_565 thumbnail from a ScreenshotResult's HardwareBuffer.
         * Prefers a shared, lazily-allocated GPU HardwareRenderer + ImageReader path to avoid
         * full-screen CPU copies and per-card EGL churn, falling back to CPU copy only when GPU
         * readback is unavailable. Always closes the HardwareBuffer and recycles intermediates.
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
                // Primary path: downscale directly on GPU via reusable HardwareRenderer + ImageReader
                renderHardwareBitmapToRgb565(hwBitmap, MAX_WIDTH, MAX_HEIGHT)?.let { return it }
                // Fallback path (e.g. Robolectric or unsupported driver): CPU copy + downscale
                swBitmap = hwBitmap.copy(Bitmap.Config.RGB_565, false)
                    ?: hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                return if (swBitmap != null) {
                    downscaleToRgb565(swBitmap, MAX_WIDTH, MAX_HEIGHT)
                } else {
                    null
                }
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
            val (dstW, dstH) = computeTargetDimensions(srcW, srcH, maxWidth, maxHeight)

            return synchronized(gpuLock) {
                renderHardwareBitmapOnceLocked(hwBitmap, srcW, srcH, dstW, dstH)?.let { return@synchronized it }
                // Retry once on a fresh HardwareRenderer + ImageReader after releasing stale GPU surface state
                releaseGpuResourcesLocked()
                renderHardwareBitmapOnceLocked(hwBitmap, srcW, srcH, dstW, dstH)
            }
        }

        private fun renderHardwareBitmapOnceLocked(
            hwBitmap: Bitmap,
            srcW: Int,
            srcH: Int,
            dstW: Int,
            dstH: Int
        ): Bitmap? {
            var image: Image? = null
            var node: RenderNode? = null
            return try {
                var renderer = gpuRenderer
                var renderNode = gpuRenderNode
                if (renderer == null || renderNode == null) {
                    releaseGpuResourcesLocked()
                    val newNode = RenderNode("SnapSwitchThumbReadback")
                    val newRenderer = HardwareRenderer()
                    gpuRenderNode = newNode
                    gpuRenderer = newRenderer
                    newRenderer.setContentRoot(newNode)
                    renderNode = newNode
                    renderer = newRenderer
                }

                var reader = gpuReader
                if (reader == null || gpuWidth != dstW || gpuHeight != dstH) {
                    // Detach the old ImageReader surface BEFORE closing it to prevent surface corruption
                    try {
                        renderer.setSurface(null)
                    } catch (_: Throwable) {
                    }
                    try {
                        reader?.close()
                    } catch (_: Throwable) {
                    }
                    recycleScratchLocked()
                    val newReader = ImageReader.newInstance(
                        dstW,
                        dstH,
                        PixelFormat.RGBA_8888,
                        2,
                        HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_CPU_READ_OFTEN
                    )
                    gpuReader = newReader
                    gpuWidth = dstW
                    gpuHeight = dstH
                    renderer.setSurface(newReader.surface)
                    reader = newReader
                } else {
                    // Drain any stale queued frame left behind by a previous render request
                    try {
                        reader.acquireLatestImage()?.close()
                    } catch (_: Throwable) {
                    }
                }

                node = renderNode
                renderNode.setPosition(0, 0, dstW, dstH)
                val canvas = renderNode.beginRecording(dstW, dstH)
                try {
                    canvas.drawBitmap(
                        hwBitmap,
                        Rect(0, 0, srcW, srcH),
                        Rect(0, 0, dstW, dstH),
                        THUMB_PAINT
                    )
                } finally {
                    renderNode.endRecording()
                }

                val syncResult = renderer.createRenderRequest()
                    .setWaitForPresent(true)
                    .syncAndDraw()
                if (syncResult == HardwareRenderer.SYNC_LOST_SURFACE_REWARD_IF_FOUND ||
                    syncResult == HardwareRenderer.SYNC_CONTEXT_IS_STOPPED
                ) {
                    releaseGpuResourcesLocked()
                    return null
                }

                image = reader.acquireLatestImage()
                if (image == null) {
                    null
                } else {
                    convertImageToRgb565Locked(image, dstW, dstH)
                }
            } catch (_: Throwable) {
                releaseGpuResourcesLocked()
                null
            } finally {
                try {
                    node?.discardDisplayList()
                } catch (_: Throwable) {
                }
                try {
                    image?.close()
                } catch (_: Throwable) {
                }
            }
        }

        private fun convertImageToRgb565Locked(
            image: Image,
            dstW: Int,
            dstH: Int
        ): Bitmap? {
            val plane = image.planes.firstOrNull() ?: return null
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            if (pixelStride != 4) return null
            val buffer = plane.buffer
            buffer.rewind()
            val rowBytes = dstW * 4
            if (rowStride < rowBytes) return null
            val paddedW = (rowStride / pixelStride).coerceAtLeast(dstW)
            val bytesNeeded = paddedW * dstH * 4
            val hasExactRowAlignment = rowStride % 4 == 0

            val scratch: Bitmap
            if (hasExactRowAlignment && buffer.remaining() >= bytesNeeded) {
                scratch = ensureScratchArgbLocked(paddedW, dstH)
                scratch.copyPixelsFromBuffer(buffer)
            } else {
                // Handle drivers that omit trailing row-stride padding on the final row
                // or report unaligned row strides.
                if (buffer.remaining() < (dstH - 1) * rowStride + rowBytes) {
                    return null
                }
                val packed = ByteArray(rowBytes * dstH)
                for (y in 0 until dstH) {
                    buffer.position(y * rowStride)
                    buffer.get(packed, y * rowBytes, rowBytes)
                }
                scratch = ensureScratchArgbLocked(dstW, dstH)
                scratch.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
            }

            val output = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.RGB_565)
            val canvas = Canvas(output)
            if (scratch.width == dstW) {
                canvas.drawBitmap(scratch, 0f, 0f, THUMB_PAINT)
            } else {
                canvas.drawBitmap(
                    scratch,
                    Rect(0, 0, dstW, dstH),
                    Rect(0, 0, dstW, dstH),
                    THUMB_PAINT
                )
            }
            return output
        }

        fun downscaleToRgb565(
            source: Bitmap,
            maxWidth: Int = MAX_WIDTH,
            maxHeight: Int = MAX_HEIGHT
        ): Bitmap {
            val srcW = source.width.coerceAtLeast(1)
            val srcH = source.height.coerceAtLeast(1)
            val (dstW, dstH) = computeTargetDimensions(srcW, srcH, maxWidth, maxHeight)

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
