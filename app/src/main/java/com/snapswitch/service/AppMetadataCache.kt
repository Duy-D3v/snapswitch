package com.snapswitch.service

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.util.LruCache

data class AppMetadata(
    val packageName: String,
    val label: String,
    val icon: Drawable?
)

/**
 * Lightweight LRU cache for resolved app labels and icons so opening the HUD
 * performs zero PackageManager binder queries on repeated switches.
 */
class AppMetadataCache(context: Context, maxEntries: Int = 24) {

    private val pm: PackageManager = context.applicationContext.packageManager
    private val cache = LruCache<String, AppMetadata>(maxEntries)

    fun get(packageName: String): AppMetadata {
        cache.get(packageName)?.let { return it }

        val resolved = try {
            val appInfo = pm.getApplicationInfo(packageName, 0)
            val label = pm.getApplicationLabel(appInfo)?.toString()?.takeIf { it.isNotBlank() }
                ?: fallbackLabel(packageName)
            val icon = try {
                pm.getApplicationIcon(appInfo)
            } catch (_: Throwable) {
                null
            }
            AppMetadata(packageName = packageName, label = label, icon = icon)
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

    fun clear() {
        cache.evictAll()
    }

    private fun fallbackLabel(packageName: String): String {
        val last = packageName.substringAfterLast('.')
        return last.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            .ifBlank { packageName }
    }
}
