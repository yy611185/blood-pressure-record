package com.example.bloodpressurerecord.domain.calculator

import com.example.bloodpressurerecord.domain.model.PeriodAverage
import com.example.bloodpressurerecord.domain.model.SessionStatPoint
import com.example.bloodpressurerecord.domain.model.StatisticsResult
import com.example.bloodpressurerecord.domain.model.TrendDayPoint
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.WeekFields
import java.util.Locale
import java.util.TreeMap
import kotlin.math.roundToInt

object HistoryStatisticsCalculator {
    private val MONTH_DAY_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd")

    fun calculate(
        sessions: List<SessionStatPoint>,
        nowMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): StatisticsResult {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zoneId).toLocalDate()
        val endExclusive = today.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
        val start7 = today.minusDays(6).atStartOfDay(zoneId).toInstant().toEpochMilli()
        val start30 = today.minusDays(29).atStartOfDay(zoneId).toInstant().toEpochMilli()
        val firstDayOfWeek = today.with(WeekFields.of(Locale.getDefault()).dayOfWeek(), 1)
        val weekStart = firstDayOfWeek.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val weekEndExclusive = firstDayOfWeek.plusDays(7).atStartOfDay(zoneId).toInstant().toEpochMilli()

        var sumSys7 = 0L
        var sumDia7 = 0L
        var count7 = 0
        var sumSys30 = 0L
        var sumDia30 = 0L
        var count30 = 0
        var highRisk30 = 0
        var weekCount = 0

        val days7 = TreeMap<LocalDate, DayAccumulator>()
        val days30 = TreeMap<LocalDate, DayAccumulator>()

        for (i in sessions.indices) {
            val s = sessions[i]
            val ts = s.measuredAt
            if (ts in weekStart until weekEndExclusive) {
                weekCount++
            }
            if (ts in start30 until endExclusive) {
                sumSys30 += s.avgSystolic
                sumDia30 += s.avgDiastolic
                count30++
                if (s.highRisk) highRisk30++
                val date = Instant.ofEpochMilli(ts).atZone(zoneId).toLocalDate()
                days30.getOrPut(date) { DayAccumulator() }.add(s.avgSystolic, s.avgDiastolic)
                if (ts >= start7) {
                    sumSys7 += s.avgSystolic
                    sumDia7 += s.avgDiastolic
                    count7++
                    days7.getOrPut(date) { DayAccumulator() }.add(s.avgSystolic, s.avgDiastolic)
                }
            }
        }

        return StatisticsResult(
            average7d = if (count7 == 0) PeriodAverage(null, null) else PeriodAverage(
                avgSystolic = (sumSys7.toDouble() / count7).roundToInt(),
                avgDiastolic = (sumDia7.toDouble() / count7).roundToInt()
            ),
            average30d = if (count30 == 0) PeriodAverage(null, null) else PeriodAverage(
                avgSystolic = (sumSys30.toDouble() / count30).roundToInt(),
                avgDiastolic = (sumDia30.toDouble() / count30).roundToInt()
            ),
            weekRecordCount = weekCount,
            highRiskCount30d = highRisk30,
            trend7d = days7.toTrendDayPoints(),
            trend30d = days30.toTrendDayPoints()
        )
    }

    private fun TreeMap<LocalDate, DayAccumulator>.toTrendDayPoints(): List<TrendDayPoint> {
        if (isEmpty()) return emptyList()
        val result = ArrayList<TrendDayPoint>(size)
        for ((date, acc) in entries) {
            result += TrendDayPoint(
                dateKey = date.format(MONTH_DAY_FORMATTER),
                avgSystolic = (acc.sumSys.toDouble() / acc.count).roundToInt(),
                avgDiastolic = (acc.sumDia.toDouble() / acc.count).roundToInt(),
                count = acc.count
            )
        }
        return result
    }

    private class DayAccumulator {
        var sumSys = 0L
        var sumDia = 0L
        var count = 0

        fun add(sys: Int, dia: Int) {
            sumSys += sys
            sumDia += dia
            count++
        }
    }
}
