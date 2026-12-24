package com.snapswitch.core

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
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
    var triggerKey: TriggerKey = TriggerKey.TAB
        private set

    @Volatile
    var zeroAnimSwitch: Boolean = true
        private set

    @Volatile
    var restoreDelayMs: Int = OPTIMAL_RESTORE_DELAY_MS
        private set

    @Volatile
    var thumbnailsEnabled: Boolean = true
        private set

    @Volatile
    var maxApps: Int = DEFAULT_MAX_APPS
        private set

    @Volatile
    var keepAliveEnabled: Boolean = defaultKeepAliveEnabled()
        private set

    @Volatile
    var keyboardOnlyMode: Boolean = true
        private set

    @Volatile
    var autoHealAccessibility: Boolean = true
        private set

    private var onChangedCallback: ((String?) -> Unit)? = null

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        reload()
        onChangedCallback?.invoke(key)
    }

    init {
        migrateIfNeeded()
        reload()
    }

    private fun migrateIfNeeded() {
        val storedSchema = prefs.getInt(KEY_SCHEMA_VERSION, 0)
        if (storedSchema < CURRENT_SCHEMA_VERSION) {
            val editor = prefs.edit()
            if (prefs.contains(KEY_MAX_APPS)) {
                val oldMax = prefs.getInt(KEY_MAX_APPS, DEFAULT_MAX_APPS)
                if (oldMax <= 10) {
                    editor.putInt(KEY_MAX_APPS, DEFAULT_MAX_APPS)
                }
            }
            editor.putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION)
            editor.apply()
        }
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
        restoreDelayMs = OPTIMAL_RESTORE_DELAY_MS
        thumbnailsEnabled = prefs.getBoolean(KEY_THUMBNAILS, true)
        maxApps = prefs.getInt(KEY_MAX_APPS, DEFAULT_MAX_APPS).coerceIn(4, 40)
        keepAliveEnabled = prefs.getBoolean(KEY_KEEP_ALIVE, defaultKeepAliveEnabled())
        keyboardOnlyMode = prefs.getBoolean(KEY_KEYBOARD_ONLY, true)
        autoHealAccessibility = prefs.getBoolean(KEY_AUTO_HEAL_A11Y, true)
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
        val clamped = count.coerceIn(4, 40)
        maxApps = clamped
        prefs.edit().putInt(KEY_MAX_APPS, clamped).apply()
    }

    fun setKeepAliveEnabled(enabled: Boolean) {
        keepAliveEnabled = enabled
        prefs.edit().putBoolean(KEY_KEEP_ALIVE, enabled).apply()
    }

    fun setKeyboardOnlyMode(enabled: Boolean) {
        keyboardOnlyMode = enabled
        prefs.edit().putBoolean(KEY_KEYBOARD_ONLY, enabled).apply()
    }

    fun setAutoHealAccessibility(enabled: Boolean) {
        autoHealAccessibility = enabled
        prefs.edit().putBoolean(KEY_AUTO_HEAL_A11Y, enabled).apply()
    }

    companion object {
        const val PREFS_NAME = "snapswitch_prefs"
        const val KEY_SCHEMA_VERSION = "prefs_schema_version"
        const val CURRENT_SCHEMA_VERSION = 2

        const val KEY_TRIGGER = "trigger_key"
        const val KEY_ZERO_ANIM = "zero_anim_switch"
        const val KEY_RESTORE_DELAY = "restore_delay_ms"
        const val KEY_THUMBNAILS = "thumbnails_enabled"
        const val KEY_MAX_APPS = "max_apps"
        const val KEY_KEEP_ALIVE = "keep_alive_enabled"
        const val KEY_KEYBOARD_ONLY = "keyboard_only_mode"
        const val KEY_AUTO_HEAL_A11Y = "auto_heal_accessibility"

        const val OPTIMAL_RESTORE_DELAY_MS = 45
        const val DEFAULT_RESTORE_DELAY_MS = OPTIMAL_RESTORE_DELAY_MS
        const val DEFAULT_MAX_APPS = 40

        val RESTORE_DELAY_OPTIONS = intArrayOf(40, 80, 150, 250)
        val MAX_APPS_OPTIONS = intArrayOf(40, 12, 20)

        fun defaultKeepAliveEnabled(): Boolean = isMiuiOrHyperOs()

        fun isMiuiOrHyperOs(): Boolean {
            val brand = Build.BRAND.orEmpty().lowercase()
            val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
            if (brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") ||
                manufacturer.contains("xiaomi") || manufacturer.contains("redmi") || manufacturer.contains("poco")
            ) {
                return true
            }
            return getSystemProperty("ro.miui.ui.version.name").isNotEmpty() ||
                getSystemProperty("ro.mi.os.version.name").isNotEmpty()
        }

        @SuppressLint("PrivateApi")
        private fun getSystemProperty(key: String): String {
            return try {
                val clazz = Class.forName("android.os.SystemProperties")
                val method = clazz.getMethod("get", String::class.java, String::class.java)
                (method.invoke(null, key, "") as? String).orEmpty()
            } catch (_: Throwable) {
                ""
            }
        }
    }
}
