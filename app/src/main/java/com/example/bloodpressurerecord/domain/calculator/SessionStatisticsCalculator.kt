package com.example.bloodpressurerecord.domain.calculator

import java.time.Instant
import java.time.ZoneId
import kotlin.math.roundToInt

/** 已保存的每次测量代表值等权参与统计，不重算历史原始读数。 */
object SessionStatisticsCalculator {
    fun isMorning(measuredAt: Long, zoneId: ZoneId): Boolean =
        Instant.ofEpochMilli(measuredAt).atZone(zoneId).hour in 5..11

    fun isEvening(measuredAt: Long, zoneId: ZoneId): Boolean =
        Instant.ofEpochMilli(measuredAt).atZone(zoneId).hour in 18..23

    fun <T> pressureAverage(
        values: List<T>, systolic: (T) -> Int, diastolic: (T) -> Int
    ): Pair<Int, Int>? {
        val count = values.size
        if (count == 0) return null
        var sumSys = 0L
        var sumDia = 0L
        for (i in 0 until count) {
            val item = values[i]
            sumSys += systolic(item)
            sumDia += diastolic(item)
        }
        return (sumSys.toDouble() / count).roundToInt() to (sumDia.toDouble() / count).roundToInt()
    }

    fun <T> pulseAverage(values: List<T>, pulse: (T) -> Int?): Int? {
        var sum = 0L
        var count = 0
        for (i in values.indices) {
            val p = pulse(values[i])
            if (p != null) {
                sum += p
                count++
            }
        }
        return if (count == 0) null else (sum.toDouble() / count).roundToInt()
    }
}
