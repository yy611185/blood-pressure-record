package com.example.bloodpressurerecord

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Looper
import androidx.core.content.ContextCompat
import com.example.bloodpressurerecord.data.repository.backup.clearLegacyBackupImportFiles
import com.example.bloodpressurerecord.update.cleanupLegacyUpdateFiles
import com.example.bloodpressurerecord.widget.AppWidgetUpdater
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class BloodPressureApplication : Application() {
    lateinit var appContainer: AppContainer
        private set

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val deferredStartupScheduled = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        appContainer = DefaultAppContainer(this)
        registerTimeAndZoneReceiver()
        schedulePostFirstFrameHousekeeping()
    }

    /**
     * 将非首帧必需的磁盘清理、日历同步与提醒自愈延后到主线程首帧空闲后在 IO 调度器执行，
     * 避免冷启动阶段提前唤醒 Room、ContentProvider 与 AlarmManager 争抢首帧资源；
     * 同时设置超时兜底以兼容无 Activity 的后台广播拉起场景。
     */
    private fun schedulePostFirstFrameHousekeeping() {
        val trigger = {
            if (deferredStartupScheduled.compareAndSet(false, true)) {
                runDeferredHousekeeping()
            }
        }
        runCatching {
            Looper.getMainLooper().queue.addIdleHandler {
                trigger()
                false
            }
        }
        applicationScope.launch(Dispatchers.IO) {
            delay(DEFERRED_HOUSEKEEPING_FALLBACK_DELAY_MS)
            trigger()
        }
    }

    private fun runDeferredHousekeeping() {
        applicationScope.launch(Dispatchers.IO) {
            val store = appContainer.appSettingsStore
            val needLegacyCleanup = store == null ||
                runCatching { store.getLegacyCleanupVersion() < LEGACY_CLEANUP_VERSION }.getOrDefault(true)
            if (needLegacyCleanup) {
                val updateOk = runCatching { cleanupLegacyUpdateFiles(filesDir, cacheDir) }.isSuccess
                val backupOk = runCatching { clearLegacyBackupImportFiles(cacheDir) }.isSuccess
                if (updateOk && backupOk && store != null) {
                    runCatching { store.setLegacyCleanupVersion(LEGACY_CLEANUP_VERSION) }
                }
            }
            runCatching { appContainer.reportCache.cleanup() }
        }
        applicationScope.launch(Dispatchers.IO) {
            val settings = appContainer.appSettingsStore?.let { store ->
                runCatching { store.settingsFlow.first() }.getOrNull()
            }
            if (settings == null ||
                settings.medicationCalendarSyncEnabled ||
                settings.medicationCalendarCleanupPending
            ) {
                runCatching { appContainer.medicationReminderCoordinator.resyncCalendar() }
            }
        }
        // 自愈：提醒链依赖“上一次广播里排下一次”。个别 ROM 吞掉一次广播后链条会断，
        // 这里在首帧完成后按当前设置重排，保证提醒最迟在下次打开应用后恢复。
        applicationScope.launch(Dispatchers.IO) {
            runCatching { appContainer.settingsRepository.refreshMeasurementReminders() }
            runCatching { appContainer.medicationReminderCoordinator.resyncAlarms() }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 深浅色切换等配置变更时同步唤醒并刷新活跃与休眠小组件实例。
        if (::appContainer.isInitialized) {
            AppWidgetUpdater.requestUpdate(this)
        }
    }

    private fun registerTimeAndZoneReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (::appContainer.isInitialized) {
                    appContainer.notifySystemTimeOrZoneChanged()
                    AppWidgetUpdater.requestUpdate(this@BloodPressureApplication)
                }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    private companion object {
        const val LEGACY_CLEANUP_VERSION = 1
        const val DEFERRED_HOUSEKEEPING_FALLBACK_DELAY_MS = 1_500L
    }
}
