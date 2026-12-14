package com.example.bloodpressurerecord.domain.calculator

import com.example.bloodpressurerecord.domain.model.AverageResult
import com.example.bloodpressurerecord.domain.model.AverageStrategy
import com.example.bloodpressurerecord.domain.model.ReadingValue
import kotlin.math.roundToInt

object AverageCalculator {
    fun calculate(
        readings: List<ReadingValue>,
        strategy: AverageStrategy = AverageStrategy.ALL
    ): AverageResult {
        require(readings.isNotEmpty()) { "readings 不能为空" }

        val startIndex = if (strategy == AverageStrategy.DISCARD_FIRST && readings.size >= 2) 1 else 0
        val count = readings.size - startIndex
        var sumSys = 0L
        var sumDia = 0L
        var sumPulse = 0L
        var pulseCount = 0
        for (i in startIndex until readings.size) {
            val r = readings[i]
            sumSys += r.systolic
            sumDia += r.diastolic
            val p = r.pulse
            if (p != null) {
                sumPulse += p
                pulseCount++
            }
        }

        return AverageResult(
            avgSystolic = (sumSys.toDouble() / count).roundToInt(),
            avgDiastolic = (sumDia.toDouble() / count).roundToInt(),
            avgPulse = if (pulseCount == 0) null else (sumPulse.toDouble() / pulseCount).roundToInt()
        )
    }
}
