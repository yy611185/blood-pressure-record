package com.example.bloodpressurerecord.data.datastore

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey

val Context.appDataStore by preferencesDataStore(name = "app_preferences")

object PreferenceKeys {
    val LARGE_TEXT = booleanPreferencesKey("large_text")
    val ENABLE_HIGH_RISK_ALERT = booleanPreferencesKey("enable_high_risk_alert")
    val SHOW_TREND_CHART = booleanPreferencesKey("show_trend_chart")
    val TREND_AGGREGATION = stringPreferencesKey("trend_aggregation")
    val SHOW_BUDDY = booleanPreferencesKey("show_buddy")
    val APPEARANCE_MODE = stringPreferencesKey("appearance_mode")
    val MORNING_REMINDER_ENABLED = booleanPreferencesKey("morning_reminder_enabled")
    val MORNING_REMINDER_TIME = stringPreferencesKey("morning_reminder_time")
    val EVENING_REMINDER_ENABLED = booleanPreferencesKey("evening_reminder_enabled")
    val EVENING_REMINDER_TIME = stringPreferencesKey("evening_reminder_time")
    val DISCARD_FIRST_READING = booleanPreferencesKey("discard_first_reading")
    val LAST_SUCCESSFUL_EXPORT_AT = longPreferencesKey("last_successful_export_at")
    val MEDICATION_REMINDER_ENABLED = booleanPreferencesKey("medication_reminder_enabled")
    val MEDICATION_CALENDAR_SYNC_ENABLED = booleanPreferencesKey("medication_calendar_sync_enabled")
    val MEDICATION_CALENDAR_ID = longPreferencesKey("medication_calendar_id")
    val MEDICATION_CALENDAR_INCLUDE_DETAILS = booleanPreferencesKey("medication_calendar_include_details")
    val MEDICATION_CALENDAR_EVENTS_MAY_EXIST = booleanPreferencesKey("medication_calendar_events_may_exist")
    val SCHEDULED_MEDICATION_TIME_IDS = stringPreferencesKey("scheduled_medication_time_ids")
    val MEDICATION_ALARM_TRIGGERS = stringSetPreferencesKey("medication_alarm_triggers")
    val LEGACY_CLEANUP_VERSION = intPreferencesKey("legacy_cleanup_version")
}
