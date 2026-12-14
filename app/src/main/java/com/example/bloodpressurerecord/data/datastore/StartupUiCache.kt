package com.example.bloodpressurerecord.data.datastore

import android.content.Context

/**
 * 极轻量冷启动首帧 UI 外观缓存（仅缓存深浅色模式、大字开关与趋势入口开关 3 项首帧门控值）。
 * DataStore 仍是唯一权威来源；本缓存仅用于在首帧渲染时避免空白底板等待异步 DataStore I/O。
 */
internal class StartupUiCache(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var lastWritten: Triple<String, Boolean, Boolean>? = null

    fun loadOrNull(): StartupSettingsState? {
        if (!prefs.getBoolean(KEY_INITIALIZED, false)) return null
        val appearance = prefs.getString(KEY_APPEARANCE_MODE, "system")
            ?.takeIf { it in VALID_APPEARANCE_MODES } ?: "system"
        val largeText = prefs.getBoolean(KEY_LARGE_TEXT, true)
        val showTrendChart = prefs.getBoolean(KEY_SHOW_TREND_CHART, true)
        lastWritten = Triple(appearance, largeText, showTrendChart)
        return StartupSettingsState(
            isReady = true,
            settings = AppSettings(
                largeTextEnabled = largeText,
                showTrendChart = showTrendChart,
                appearanceMode = appearance
            )
        )
    }

    fun update(settings: AppSettings) {
        val next = Triple(settings.appearanceMode, settings.largeTextEnabled, settings.showTrendChart)
        if (next == lastWritten) return
        lastWritten = next
        prefs.edit()
            .putBoolean(KEY_INITIALIZED, true)
            .putString(KEY_APPEARANCE_MODE, settings.appearanceMode)
            .putBoolean(KEY_LARGE_TEXT, settings.largeTextEnabled)
            .putBoolean(KEY_SHOW_TREND_CHART, settings.showTrendChart)
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "startup_ui_cache"
        const val KEY_INITIALIZED = "initialized"
        const val KEY_APPEARANCE_MODE = "appearance_mode"
        const val KEY_LARGE_TEXT = "large_text"
        const val KEY_SHOW_TREND_CHART = "show_trend_chart"
        val VALID_APPEARANCE_MODES = setOf("system", "light", "dark")
    }
}
