package com.example.bloodpressurerecord.reminder

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.example.bloodpressurerecord.BloodPressureApplication
import com.example.bloodpressurerecord.widget.AppWidgetUpdater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        when (action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> Unit
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    !context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
                ) return
            }
            else -> return
        }
        val pendingResult = goAsync()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                val appContext = context.applicationContext
                val container = (appContext as BloodPressureApplication).appContainer
                if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                    attempt("legacy notification cleanup") {
                        container.medicationReminderCoordinator.migrateLegacyNotifications()
                    }
                }
                attempt("measurement reminder reschedule") {
                    container.settingsRepository.refreshMeasurementReminders()
                }
                attempt("medication reminder reschedule") {
                    container.medicationReminderCoordinator.resyncAlarms()
                }
                if (action != AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED) {
                    attempt("widget refresh") { AppWidgetUpdater.updateNow(appContext) }
                }
                if (action == Intent.ACTION_TIMEZONE_CHANGED) {
                    attempt("medication calendar reschedule") {
                        container.medicationReminderCoordinator.resyncCalendar()
                    }
                }
            } finally {
                pendingResult.finish()
                scope.cancel()
            }
        }
    }

    private suspend fun attempt(task: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Log.w("BootReceiver", "Failed: $task")
        }
    }
}
