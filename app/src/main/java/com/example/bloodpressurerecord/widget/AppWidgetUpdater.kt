package com.example.bloodpressurerecord.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 数据或配置变化后刷新桌面小部件：
 * - 通过缓存的实例活跃标记在无小部件时零开销短路，避免每次数据库写入触发 Binder IPC；
 * - 递增 [refreshSignal] 通知正在运行的 Glance 会话刷新主题等配置；
 * - 调用 [updateAll] 唤醒休眠中的桌面组件实例。
 */
object AppWidgetUpdater {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _refreshSignal = MutableStateFlow(0L)
    val refreshSignal: StateFlow<Long> = _refreshSignal.asStateFlow()

    @Volatile
    private var hasActiveWidgets: Boolean? = null

    internal fun setHasActiveWidgets(active: Boolean) {
        hasActiveWidgets = active
    }

    private fun checkHasWidgets(context: Context): Boolean {
        hasActiveWidgets?.let { return it }
        val active = runCatching {
            val manager = AppWidgetManager.getInstance(context)
            manager.getAppWidgetIds(ComponentName(context, BloodPressureWidgetReceiver::class.java)).isNotEmpty()
        }.getOrDefault(true)
        hasActiveWidgets = active
        return active
    }

    fun requestUpdate(context: Context) {
        val appContext = context.applicationContext
        if (hasActiveWidgets == false) return
        scope.launch {
            runCatching { updateNow(appContext) }
        }
    }

    suspend fun updateNow(context: Context) {
        val appContext = context.applicationContext
        if (!checkHasWidgets(appContext)) return
        _refreshSignal.update { it + 1L }
        BloodPressureWidget().updateAll(appContext)
    }
}
