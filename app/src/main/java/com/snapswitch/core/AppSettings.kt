package com.snapswitch.core

import android.content.Context
import android.content.SharedPreferences
import android.view.KeyEvent

enum class TriggerKey(
    val prefValue: String,
    val label: String,
    val keyCode: Int
) {
    TAB("tab", "Alt + Tab", KeyEvent.KEYCODE_TAB),
    GRAVE("grave", "Alt + Grave (`)", KeyEvent.KEYCODE_GRAVE),
    Q("q", "Alt + Q", KeyEvent.KEYCODE_Q);

    companion object {
        fun fromPref(value: String?): TriggerKey =
            entries.firstOrNull { it.prefValue == value } ?: TAB
    }
}

class SnapSwitchPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    var triggerKey: TriggerKey = TriggerKey.fromPref(prefs.getString(KEY_TRIGGER, TriggerKey.TAB.prefValue))
        private set

    @Volatile
    var zeroAnimSwitch: Boolean = prefs.getBoolean(KEY_ZERO_ANIM, true)
        private set

    @Volatile
    var restoreDelayMs: Int = prefs.getInt(KEY_RESTORE_DELAY, DEFAULT_RESTORE_DELAY_MS)
        private set

    @Volatile
    var thumbnailsEnabled: Boolean = prefs.getBoolean(KEY_THUMBNAILS, true)
        private set

    @Volatile
    var maxApps: Int = prefs.getInt(KEY_MAX_APPS, DEFAULT_MAX_APPS)
        private set

    private var onChangedCallback: ((String?) -> Unit)? = null

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        reload()
        onChangedCallback?.invoke(key)
    }

    fun registerListener(callback: (String?) -> Unit) {
        onChangedCallback = callback
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener() {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        onChangedCallback = null
    }

    fun reload() {
        triggerKey = TriggerKey.fromPref(prefs.getString(KEY_TRIGGER, TriggerKey.TAB.prefValue))
        zeroAnimSwitch = prefs.getBoolean(KEY_ZERO_ANIM, true)
        restoreDelayMs = prefs.getInt(KEY_RESTORE_DELAY, DEFAULT_RESTORE_DELAY_MS).coerceIn(30, 1000)
        thumbnailsEnabled = prefs.getBoolean(KEY_THUMBNAILS, true)
        maxApps = prefs.getInt(KEY_MAX_APPS, DEFAULT_MAX_APPS).coerceIn(4, 20)
    }

    fun setTriggerKey(value: TriggerKey) {
        triggerKey = value
        prefs.edit().putString(KEY_TRIGGER, value.prefValue).apply()
    }

    fun setZeroAnimSwitch(enabled: Boolean) {
        zeroAnimSwitch = enabled
        prefs.edit().putBoolean(KEY_ZERO_ANIM, enabled).apply()
    }

    fun setRestoreDelayMs(delayMs: Int) {
        val clamped = delayMs.coerceIn(30, 1000)
        restoreDelayMs = clamped
        prefs.edit().putInt(KEY_RESTORE_DELAY, clamped).apply()
    }

    fun setThumbnailsEnabled(enabled: Boolean) {
        thumbnailsEnabled = enabled
        prefs.edit().putBoolean(KEY_THUMBNAILS, enabled).apply()
    }

    fun setMaxApps(count: Int) {
        val clamped = count.coerceIn(4, 20)
        maxApps = clamped
        prefs.edit().putInt(KEY_MAX_APPS, clamped).apply()
    }

    companion object {
        const val PREFS_NAME = "snapswitch_prefs"
        const val KEY_TRIGGER = "trigger_key"
        const val KEY_ZERO_ANIM = "zero_anim_switch"
        const val KEY_RESTORE_DELAY = "restore_delay_ms"
        const val KEY_THUMBNAILS = "thumbnails_enabled"
        const val KEY_MAX_APPS = "max_apps"

        const val DEFAULT_RESTORE_DELAY_MS = 80
        const val DEFAULT_MAX_APPS = 16

        val RESTORE_DELAY_OPTIONS = intArrayOf(40, 80, 150, 250)
        val MAX_APPS_OPTIONS = intArrayOf(8, 12, 16, 20)
    }
}
