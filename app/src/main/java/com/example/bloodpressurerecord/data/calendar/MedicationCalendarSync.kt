package com.example.bloodpressurerecord.data.calendar

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import com.example.bloodpressurerecord.data.repository.MedicationSlot
import com.example.bloodpressurerecord.data.datastore.AppSettingsStore
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class MedicationCalendarTarget(
    val id: Long,
    val displayName: String,
    val accountName: String
)

/**
 * 把服药提醒写入系统日历：每个服药时间点一条“每日重复”日程（带日历提醒），
 * 由系统日历应用负责通知/闹钟，与应用内精确闹钟互为双保险。
 *
 * 事件通过 CUSTOM_APP_PACKAGE + 描述标记识别归属，同步时保留配置未变的日程，
 * 修改时间、删除药品或关闭开关后不会留下孤儿日程。
 */
class MedicationCalendarSync(
    private val context: Context,
    private val zoneProvider: () -> ZoneId = ZoneId::systemDefault,
    private val settingsStore: AppSettingsStore = AppSettingsStore(context)
) {

    private fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    suspend fun loadTargets(): List<MedicationCalendarTarget> = withContext(Dispatchers.IO) {
        check(hasPermission()) { "请先授权日历读写权限" }
        cleanUnconfiguredEvents()
        findWritableCalendars()
    }

    /** 旧版开启过同步但未明确选择日历，移除这些旧日程并等待用户重新确认。 */
    suspend fun cleanUnconfiguredEvents(requirePermission: Boolean = false) = rebuildMutex.withLock {
        withContext(Dispatchers.IO) {
            val settings = settingsStore.settingsFlow.first()
            if (settings.medicationCalendarSyncEnabled ||
                !settings.medicationCalendarCleanupPending
            ) return@withContext
            if (!hasPermission()) {
                check(!requirePermission) { "请授予日历读写权限以清理旧日程" }
                return@withContext
            }
            findOurEvents().forEach { deleteEvent(it.id) }
            settingsStore.setCalendarEventsMayExist(false)
        }
    }

    suspend fun rebuild(loadSlots: suspend (LocalDate) -> List<MedicationSlot>) = rebuildMutex.withLock {
        withContext(Dispatchers.IO) {
            val settings = settingsStore.settingsFlow.first()
            val calendarId = settings.medicationCalendarId ?: return@withContext
            check(hasPermission()) { "请授予日历读写权限以同步服药提醒" }
            check(findWritableCalendars().any { it.id == calendarId }) {
                "所选日历已不可写，请重新选择"
            }
            // 持锁后读取最新服药计划，并为本轮读取和写入共用一个时区。
            val zone = zoneProvider()
            val today = LocalDate.now(zone)
            val desired = loadSlots(today).map { slot ->
                val title = if (settings.medicationCalendarIncludeDetails) {
                    "服药提醒：${slot.name} ${slot.dosage}".trimEnd()
                } else "服药提醒"
                DailyEvent(calendarId, title, LocalTime.parse(slot.timeText), zone)
            }
            val existing = findOurEvents()
            val matching = existing.filter { it.schedule != null }
                .groupBy { it.schedule }.mapValues { (_, events) -> ArrayDeque(events) }
            val missing = mutableListOf<DailyEvent>()
            val retained = mutableSetOf<Long>()
            desired.forEach { schedule ->
                val match = matching[schedule]?.removeFirstOrNull()
                if (match == null) missing += schedule else retained += match.id
            }
            val obsolete = existing.filterNot { it.id in retained }
            if (missing.isEmpty() && obsolete.isEmpty()) {
                val hasEvents = desired.isNotEmpty()
                if (settingsStore.calendarEventsMayExist.first() != hasEvents) {
                    settingsStore.setCalendarEventsMayExist(hasEvents)
                }
                return@withContext
            }

            // 先记状态再创建，进程退出或创建失败时仍能重试清理。
            if (desired.isNotEmpty() || existing.isNotEmpty()) settingsStore.setCalendarEventsMayExist(true)
            val created = mutableListOf<Long>()
            try {
                missing.forEach { created += insertDailyEvent(it, today) }
            } catch (throwable: Throwable) {
                // 创建失败保留旧日程，只回滚本轮新建的日程。
                created.asReversed().forEach { runCatching { deleteEvent(it) } }
                throw throwable
            }
            // 新计划完整后才清理旧日程。若删除失败，已就绪的日程保留供下次同步复用。
            obsolete.forEach { deleteEvent(it.id) }
            settingsStore.setCalendarEventsMayExist(desired.isNotEmpty())
        }
    }

    private data class DailyEvent(val calendarId: Long, val title: String, val time: LocalTime, val zone: ZoneId)
    private data class ExistingEvent(val id: Long, val schedule: DailyEvent?)

    private val ownershipSelection = "${CalendarContract.Events.CUSTOM_APP_PACKAGE} = ? AND " +
        "${CalendarContract.Events.DESCRIPTION} = ? AND ${CalendarContract.Events.DELETED} = 0"
    private val ownershipArgs = arrayOf(context.packageName, EVENT_DESCRIPTION)

    private fun findOurEvents(): List<ExistingEvent> {
        val events = mutableListOf<ExistingEvent>()
        val cursor = context.contentResolver.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(CalendarContract.Events._ID, CalendarContract.Events.CALENDAR_ID,
                CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART,
                CalendarContract.Events.EVENT_TIMEZONE, CalendarContract.Events.DURATION,
                CalendarContract.Events.RRULE, CalendarContract.Events.HAS_ALARM),
            ownershipSelection,
            ownershipArgs,
            null
        ) ?: error("无法读取本应用的日历日程")
        cursor.use {
            while (cursor.moveToNext()) {
                val zone = cursor.getString(4)?.let { runCatching { ZoneId.of(it) }.getOrNull() }
                val schedule = if (zone != null && !cursor.isNull(3) &&
                    cursor.getString(5) == EVENT_DURATION && cursor.getString(6) == EVENT_RECURRENCE &&
                    cursor.getInt(7) == 1
                ) {
                    val time = Instant.ofEpochMilli(cursor.getLong(3)).atZone(zone).toLocalTime()
                    DailyEvent(cursor.getLong(1), cursor.getString(2).orEmpty(), time, zone)
                } else null
                events += ExistingEvent(cursor.getLong(0), schedule)
            }
        }
        return events
    }

    private fun deleteEvent(eventId: Long) {
        val resolver = context.contentResolver
        val eventsUri = CalendarContract.Events.CONTENT_URI
        val selection = "$ownershipSelection AND ${CalendarContract.Events._ID} = ?"
        val args = ownershipArgs + eventId.toString()
        val deleted = resolver.delete(eventsUri, selection, args)
        if (deleted == 0) {
            // 日历应用可能已删除该行，或用户已更改它的归属标记。
            val cursor = resolver.query(eventsUri, arrayOf(CalendarContract.Events._ID),
                selection, args, null) ?: error("无法确认日历日程状态")
            cursor.use { check(!it.moveToFirst()) { "无法删除本应用的日历日程" } }
        }
    }

    private fun findWritableCalendars(): List<MedicationCalendarTarget> {
        val resolver = context.contentResolver
        val calendars = mutableListOf<MedicationCalendarTarget>()
        val cursor = resolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(
                CalendarContract.Calendars._ID,
                CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
                CalendarContract.Calendars.VISIBLE,
                CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                CalendarContract.Calendars.ACCOUNT_NAME
            ),
            null,
            null,
            null
        ) ?: error("无法读取可写日历列表")
        cursor.use {
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val access = cursor.getInt(1)
                val visible = cursor.getInt(2) == 1
                if (access >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR && visible) {
                    calendars += MedicationCalendarTarget(
                        id = id,
                        displayName = cursor.getString(3).orEmpty().ifBlank { "日历 $id" },
                        accountName = cursor.getString(4).orEmpty()
                    )
                }
            }
        }
        return calendars.sortedWith(compareBy({ it.displayName }, { it.accountName }, { it.id }))
    }

    private fun insertDailyEvent(event: DailyEvent, today: LocalDate): Long {
        val localStart = today.atTime(event.time)
        // 跳过 DST 缺失的本地时刻，避免重复日程永久以调整后的时间开始。
        val date = if (event.zone.rules.getValidOffsets(localStart).isEmpty()) today.plusDays(1) else today
        val start = date.atTime(event.time).atZone(event.zone).toInstant().toEpochMilli()
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, event.calendarId)
            put(CalendarContract.Events.TITLE, event.title)
            put(CalendarContract.Events.DESCRIPTION, EVENT_DESCRIPTION)
            put(CalendarContract.Events.DTSTART, start)
            // 重复日程用 DURATION（RFC5545），不能用 DTEND。
            put(CalendarContract.Events.DURATION, EVENT_DURATION)
            put(CalendarContract.Events.RRULE, EVENT_RECURRENCE)
            put(CalendarContract.Events.EVENT_TIMEZONE, event.zone.id)
            put(CalendarContract.Events.CUSTOM_APP_PACKAGE, context.packageName)
            put(CalendarContract.Events.HAS_ALARM, 1)
        }
        val eventUri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?: error("无法写入日历日程")
        val eventId = runCatching { ContentUris.parseId(eventUri) }.getOrElse { throwable ->
            val deleted = context.contentResolver.delete(eventUri, null, null)
            check(deleted == 1) { "无法回滚无效的日历日程" }
            throw IllegalStateException("日历日程返回了无效 URI", throwable)
        }
        try {
            val reminderUri = context.contentResolver.insert(
                CalendarContract.Reminders.CONTENT_URI,
                ContentValues().apply {
                    put(CalendarContract.Reminders.EVENT_ID, eventId)
                    put(CalendarContract.Reminders.MINUTES, 0)
                    put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
                }
            )
            if (reminderUri == null) error("无法为日历日程写入提醒")
        } catch (throwable: Throwable) {
            runCatching { deleteEvent(eventId) }
            throw throwable
        }
        return eventId
    }

    companion object {
        private val rebuildMutex = Mutex()
        private const val EVENT_DURATION = "PT10M"
        private const val EVENT_RECURRENCE = "FREQ=DAILY"
        const val EVENT_DESCRIPTION = "由「血压记录」App自动创建的服药提醒日程"
    }
}
