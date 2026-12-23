package com.snapswitch.service

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.util.LruCache
import com.snapswitch.core.ThumbnailCache

data class AppMetadata(
    val packageName: String,
    val label: String,
    val icon: Drawable?,
    val tintColorTop: Int = 0xFF232834.toInt(),
    val tintColorBottom: Int = 0xFF151820.toInt()
)

/**
 * Lightweight LRU cache for resolved app labels, icons, and dominant gradient tints
 * so opening the HUD performs zero PackageManager binder queries on repeated switches.
 */
class AppMetadataCache(context: Context, maxEntries: Int = 48) {

    private val pm: PackageManager = context.applicationContext.packageManager
    private val cache = LruCache<String, AppMetadata>(maxEntries)

    fun get(packageName: String): AppMetadata {
        cache.get(packageName)?.let { return it }

        val resolved = try {
            val appInfo = pm.getApplicationInfo(packageName, 0)
            val appLabel = pm.getApplicationLabel(appInfo)?.toString()?.trim().orEmpty()
            val label = if (appLabel.isNotBlank() && appLabel != packageName) {
                appLabel
            } else {
                pm.getLaunchIntentForPackage(packageName)
                    ?.let { pm.resolveActivity(it, 0)?.loadLabel(pm)?.toString()?.trim() }
                    ?.takeIf { it.isNotBlank() && it != packageName }
                    ?: fallbackLabel(packageName)
            }
            val icon = try {
                pm.getApplicationIcon(appInfo)
            } catch (_: Throwable) {
                null
            }
            val (tintTop, tintBottom) = ThumbnailCache.extractDominantTintColors(icon)
            AppMetadata(
                packageName = packageName,
                label = label,
                icon = icon,
                tintColorTop = tintTop,
                tintColorBottom = tintBottom
            )
        } catch (_: Throwable) {
            AppMetadata(
                packageName = packageName,
                label = fallbackLabel(packageName),
                icon = null
            )
        }

        cache.put(packageName, resolved)
        return resolved
    }

    fun trimToSize(maxSize: Int) {
        cache.trimToSize(maxSize.coerceAtLeast(0))
    }

    fun clear() {
        cache.evictAll()
    }

    private fun fallbackLabel(packageName: String): String {
        val last = packageName.substringAfterLast('.')
        return last.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            .ifBlank { packageName }
    }
}
