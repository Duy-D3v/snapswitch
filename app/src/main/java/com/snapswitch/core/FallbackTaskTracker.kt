package com.snapswitch.core

import com.snapswitch.RecentTaskInfo

/**
 * In-memory MRU tracker fed by AccessibilityService TYPE_WINDOW_STATE_CHANGED events.
 * Acts as both a graceful non-Shizuku fallback and an instant foreground package cache.
 */
class FallbackTaskTracker(
    private val excludedPackages: Set<String> = RecentsParser.DEFAULT_EXCLUDED_PACKAGES,
    private val maxCapacity: Int = 20
) {
    private val lock = Any()
    private val mruList = ArrayDeque<RecentTaskInfo>(maxCapacity)

    @Volatile
    var currentForegroundPackage: String? = null
        private set

    fun recordForeground(packageName: String, className: String? = null, timestampMs: Long = System.currentTimeMillis()) {
        if (packageName.isBlank()) return
        currentForegroundPackage = packageName
        if (packageName in excludedPackages) return

        val component = if (!className.isNullOrBlank() && className.contains('.')) {
            "$packageName/$className"
        } else {
            ""
        }

        synchronized(lock) {
            mruList.removeAll { it.packageName == packageName }
            mruList.addFirst(
                RecentTaskInfo(
                    taskId = -1,
                    packageName = packageName,
                    componentName = component,
                    lastActiveTime = timestampMs
                )
            )
            while (mruList.size > maxCapacity) {
                mruList.removeLast()
            }
        }
    }

    fun getRecentTasks(maxCount: Int): List<RecentTaskInfo> {
        if (maxCount <= 0) return emptyList()
        synchronized(lock) {
            return mruList.take(maxCount)
        }
    }

    fun remove(packageName: String) {
        if (packageName.isBlank()) return
        synchronized(lock) {
            mruList.removeAll { it.packageName == packageName }
            if (currentForegroundPackage == packageName) {
                currentForegroundPackage = mruList.firstOrNull()?.packageName
            }
        }
    }

    fun size(): Int = synchronized(lock) { mruList.size }
}
