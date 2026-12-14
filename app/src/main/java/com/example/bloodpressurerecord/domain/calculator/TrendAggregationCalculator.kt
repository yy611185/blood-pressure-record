package com.example.bloodpressurerecord.domain.calculator

import com.example.bloodpressurerecord.domain.model.TrendAggregation
import com.example.bloodpressurerecord.domain.model.TrendPoint
import com.example.bloodpressurerecord.domain.model.TrendRange
import com.example.bloodpressurerecord.domain.model.TrendRecord
import com.example.bloodpressurerecord.domain.model.TrendSeries
import com.example.bloodpressurerecord.domain.time.MeasurementTimestampValidator
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/** 派生展示节点，不重算或改写已保存的 Session 代表值。 */
object TrendAggregationCalculator {
    fun build(
        records: List<TrendRecord>,
        range: TrendRange,
        nowMillis: Long,
        zoneId: ZoneId,
        aggregation: TrendAggregation,
        targetSystolic: Int? = null,
        targetDiastolic: Int? = null
    ): TrendSeries {
        if (aggregation == TrendAggregation.RAW) {
            return TrendSeriesCalculator.build(
                records, range, nowMillis, zoneId, targetSystolic, targetDiastolic
            )
        }

        val requestedStart = TrendSeriesCalculator.rangeStart(range, nowMillis, zoneId)
        val latestAllowed = MeasurementTimestampValidator.latestAllowed(nowMillis)
        val sorted = TrendSeriesCalculator.filterAndSort(records, requestedStart, latestAllowed)

        val count = sorted.size
        val firstMeasuredAt = if (count > 0) sorted[0].measuredAt else null
        val lastMeasuredAt = if (count > 0) sorted[count - 1].measuredAt else null
        val seriesStart = when {
            range != TrendRange.ALL -> requestedStart
            firstMeasuredAt != null -> firstMeasuredAt
            else -> Instant.ofEpochMilli(nowMillis)
                .atZone(zoneId)
                .toLocalDate()
                .minusDays(1)
                .atStartOfDay(zoneId)
                .toInstant()
                .toEpochMilli()
        }
        val seriesEnd = maxOf(nowMillis, lastMeasuredAt ?: nowMillis, seriesStart + 1L)
        if (count == 0) {
            return TrendSeries(
                range = range,
                points = emptyList(),
                rawRecordCount = 0,
                averageSystolic = null,
                averageDiastolic = null,
                averagePulse = null,
                yAxis = TrendSeriesCalculator.calculateYAxis(emptyList(), targetSystolic, targetDiastolic),
                rangeStart = seriesStart,
                rangeEnd = seriesEnd,
                aggregation = aggregation,
                windowStart = requestedStart,
                firstMeasuredAt = null,
                lastMeasuredAt = null
            )
        }

        val lastIncluded = maxOf(nowMillis, lastMeasuredAt ?: nowMillis)
        val endExclusive = lastIncluded.coerceAtMost(Long.MAX_VALUE - 1L) + 1L

        val points = ArrayList<TrendPoint>(minOf(count, 400))
        var totalSumSys = 0L
        var totalSumDia = 0L
        var totalSumPulse = 0L
        var totalPulseCount = 0

        // 单调自然日边界游标：仅在跨越本地自然日时调用 ZoneId，从 O(N) 降至 O(D) 且完整支持 DST/闰年。
        var currentDate: LocalDate? = null
        var dayStartMs = 0L
        var dayEndExclusiveMs = 0L

        var dayCount = 0
        var daySumSys = 0L
        var daySumDia = 0L
        var daySumPulse = 0L
        var dayPulseCount = 0
        var dayMinSys = Int.MAX_VALUE
        var dayMaxSys = Int.MIN_VALUE
        var dayMinDia = Int.MAX_VALUE
        var dayMaxDia = Int.MIN_VALUE
        var dayMinPulse = Int.MAX_VALUE
        var dayMaxPulse = Int.MIN_VALUE
        var dayHighRisk = false
        var dayFirstTs = 0L
        var dayLastTs = 0L
        var dayIds = ArrayList<String>(4)

        fun flushDay() {
            val date = currentDate ?: return
            if (dayCount <= 0) return
            val systolic = (daySumSys.toDouble() / dayCount).roundToInt()
            val diastolic = (daySumDia.toDouble() / dayCount).roundToInt()
            val pulse = if (dayPulseCount > 0) (daySumPulse.toDouble() / dayPulseCount).roundToInt() else null
            points += TrendPoint(
                id = "day:$date",
                // 以当天实际样本的时间中点定位。
                timestamp = dayFirstTs + (dayLastTs - dayFirstTs) / 2L,
                intervalStart = maxOf(dayStartMs, seriesStart),
                intervalEndExclusive = minOf(dayEndExclusiveMs, endExclusive),
                systolic = systolic,
                diastolic = diastolic,
                pulse = pulse,
                category = BloodPressureRules.category(systolic, diastolic).name,
                containsHighRiskReading = dayHighRisk,
                recordCount = dayCount,
                aggregation = aggregation,
                systolicMin = dayMinSys,
                systolicMax = dayMaxSys,
                diastolicMin = dayMinDia,
                diastolicMax = dayMaxDia,
                pulseMin = if (dayPulseCount > 0) dayMinPulse else null,
                pulseMax = if (dayPulseCount > 0) dayMaxPulse else null,
                pulseRecordCount = dayPulseCount,
                sourceRecordIds = dayIds
            )
        }

        for (i in 0 until count) {
            val record = sorted[i]
            val ts = record.measuredAt
            if (currentDate == null || ts < dayStartMs || ts >= dayEndExclusiveMs) {
                flushDay()
                val nextDate = if (currentDate != null && ts >= dayEndExclusiveMs) {
                    val candidate = currentDate.plusDays(1)
                    val candidateEnd = candidate.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
                    if (ts < candidateEnd) {
                        dayStartMs = dayEndExclusiveMs
                        dayEndExclusiveMs = candidateEnd
                        candidate
                    } else {
                        val resolved = Instant.ofEpochMilli(ts).atZone(zoneId).toLocalDate()
                        dayStartMs = resolved.atStartOfDay(zoneId).toInstant().toEpochMilli()
                        dayEndExclusiveMs = resolved.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
                        resolved
                    }
                } else {
                    val resolved = Instant.ofEpochMilli(ts).atZone(zoneId).toLocalDate()
                    dayStartMs = resolved.atStartOfDay(zoneId).toInstant().toEpochMilli()
                    dayEndExclusiveMs = resolved.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
                    resolved
                }
                currentDate = nextDate
                dayCount = 0
                daySumSys = 0L
                daySumDia = 0L
                daySumPulse = 0L
                dayPulseCount = 0
                dayMinSys = Int.MAX_VALUE
                dayMaxSys = Int.MIN_VALUE
                dayMinDia = Int.MAX_VALUE
                dayMaxDia = Int.MIN_VALUE
                dayMinPulse = Int.MAX_VALUE
                dayMaxPulse = Int.MIN_VALUE
                dayHighRisk = false
                dayFirstTs = ts
                dayLastTs = ts
                dayIds = ArrayList(4)
            }

            val sys = record.systolic
            val dia = record.diastolic
            val p = record.pulse

            totalSumSys += sys
            totalSumDia += dia
            dayCount++
            daySumSys += sys
            daySumDia += dia
            if (sys < dayMinSys) dayMinSys = sys
            if (sys > dayMaxSys) dayMaxSys = sys
            if (dia < dayMinDia) dayMinDia = dia
            if (dia > dayMaxDia) dayMaxDia = dia
            if (p != null) {
                totalSumPulse += p
                totalPulseCount++
                daySumPulse += p
                dayPulseCount++
                if (p < dayMinPulse) dayMinPulse = p
                if (p > dayMaxPulse) dayMaxPulse = p
            }
            if (record.containsHighRiskReading) dayHighRisk = true
            dayLastTs = ts
            dayIds += record.id
        }
        flushDay()

        return TrendSeries(
            range = range,
            points = points,
            rawRecordCount = count,
            averageSystolic = (totalSumSys.toDouble() / count).roundToInt(),
            averageDiastolic = (totalSumDia.toDouble() / count).roundToInt(),
            averagePulse = if (totalPulseCount > 0) (totalSumPulse.toDouble() / totalPulseCount).roundToInt() else null,
            yAxis = TrendSeriesCalculator.calculateYAxis(points, targetSystolic, targetDiastolic),
            rangeStart = seriesStart,
            rangeEnd = seriesEnd,
            aggregation = aggregation,
            windowStart = requestedStart,
            firstMeasuredAt = firstMeasuredAt,
            lastMeasuredAt = lastMeasuredAt
        )
    }
}
