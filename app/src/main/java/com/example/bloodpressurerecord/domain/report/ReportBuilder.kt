package com.example.bloodpressurerecord.domain.report

import com.example.bloodpressurerecord.domain.calculator.CategoryCalculator
import com.example.bloodpressurerecord.domain.calculator.SessionStatisticsCalculator
import com.example.bloodpressurerecord.domain.model.BloodPressureCategory
import java.time.Instant
import java.time.LocalDate
import java.util.EnumMap

object ReportBuilder {
    fun build(
        snapshot: ReportSnapshot, period: ReportPeriod, options: ReportOptions, generatedAtMillis: Long
    ): BpReport? {
        require(options.template != ReportTemplate.HOME_SEVEN_DAY || period.dayCount == ReportPolicy.SEVEN_DAY_LENGTH) {
            "7 日监测模板的统计周期必须为 7 天。"
        }
        val startInclusive = period.startInclusive
        val endExclusive = period.endExclusive
        val zoneId = period.zoneId
        val includeNotes = options.includeNotes

        val records = ArrayList<ReportMeasurement>(snapshot.measurements.size)
        var alreadySorted = true
        var prevTs = Long.MIN_VALUE
        var prevId = ""
        for (item in snapshot.measurements) {
            val ts = item.measuredAt
            if (ts >= startInclusive && ts < endExclusive) {
                val mapped = if (includeNotes || item.note == null) item else item.copy(note = null)
                if (alreadySorted && records.isNotEmpty() &&
                    (ts < prevTs || (ts == prevTs && mapped.id < prevId))
                ) {
                    alreadySorted = false
                }
                prevTs = ts
                prevId = mapped.id
                records += mapped
            }
        }
        if (records.isEmpty()) return null
        if (!alreadySorted) {
            records.sortWith(compareBy<ReportMeasurement> { it.measuredAt }.thenBy { it.id })
        }

        val dayBuckets = HashMap<LocalDate, DayBucket>()
        val allMorning = ArrayList<ReportMeasurement>()
        val allEvening = ArrayList<ReportMeasurement>()
        val notes = ArrayList<ReportNote>()
        var noteRef = 0

        for (record in records) {
            val zoned = Instant.ofEpochMilli(record.measuredAt).atZone(zoneId)
            val localDate = zoned.toLocalDate()
            val hour = zoned.hour
            val bucket = dayBuckets.getOrPut(localDate) { DayBucket() }
            bucket.all += record
            when (hour) {
                in 5..11 -> {
                    bucket.morning += record
                    allMorning += record
                }
                in 18..23 -> {
                    bucket.evening += record
                    allEvening += record
                }
                else -> bucket.other += record
            }
            val trimmedNote = record.note?.trim()
            if (!trimmedNote.isNullOrEmpty()) {
                noteRef++
                notes += ReportNote(noteRef, localDate, trimmedNote, record.id)
            }
        }

        val isSevenDay = options.template == ReportTemplate.HOME_SEVEN_DAY
        val categoryCounts = EnumMap<BloodPressureCategory, Int>(BloodPressureCategory::class.java)
        val days = ArrayList<ReportDay>(period.dayCount)
        for (offset in 0 until period.dayCount) {
            val date = period.startDate.plusDays(offset.toLong())
            val bucket = dayBuckets[date]
            if (bucket == null) {
                days += ReportDay(
                    date = date,
                    average = EMPTY_AVERAGE,
                    morning = emptyList(),
                    evening = emptyList(),
                    other = emptyList(),
                    category = null,
                    systolicMin = null,
                    systolicMax = null,
                    diastolicMin = null,
                    diastolicMax = null
                )
                continue
            }
            val average = average(bucket.all)
            val category = average.systolic?.let { CategoryCalculator.calculate(it, requireNotNull(average.diastolic)) }
            if (category != null) {
                categoryCounts[category] = (categoryCounts[category] ?: 0) + 1
            }

            var sysMin: Int? = null
            var sysMax: Int? = null
            var diaMin: Int? = null
            var diaMax: Int? = null
            if (isSevenDay) {
                val mAvg = average(bucket.morning)
                val eAvg = average(bucket.evening)
                mAvg.systolic?.let { s ->
                    sysMin = s; sysMax = s
                }
                eAvg.systolic?.let { s ->
                    sysMin = if (sysMin == null) s else minOf(sysMin!!, s)
                    sysMax = if (sysMax == null) s else maxOf(sysMax!!, s)
                }
                mAvg.diastolic?.let { d ->
                    diaMin = d; diaMax = d
                }
                eAvg.diastolic?.let { d ->
                    diaMin = if (diaMin == null) d else minOf(diaMin!!, d)
                    diaMax = if (diaMax == null) d else maxOf(diaMax!!, d)
                }
            } else {
                var minS = Int.MAX_VALUE
                var maxS = Int.MIN_VALUE
                var minD = Int.MAX_VALUE
                var maxD = Int.MIN_VALUE
                for (r in bucket.all) {
                    if (r.systolic < minS) minS = r.systolic
                    if (r.systolic > maxS) maxS = r.systolic
                    if (r.diastolic < minD) minD = r.diastolic
                    if (r.diastolic > maxD) maxD = r.diastolic
                }
                sysMin = minS
                sysMax = maxS
                diaMin = minD
                diaMax = maxD
            }
            days += ReportDay(
                date = date,
                average = average,
                morning = bucket.morning,
                evening = bucket.evening,
                other = bucket.other,
                category = category,
                systolicMin = sysMin,
                systolicMax = sysMax,
                diastolicMin = diaMin,
                diastolicMax = diaMax
            )
        }

        val medications = if (options.includeMedications) {
            val startEpochDay = period.startDate.toEpochDay()
            val endEpochDay = period.endDate.toEpochDay()
            val intakeCountsByMed = HashMap<Long, Int>()
            for (intake in snapshot.intakes) {
                if (intake.epochDay in startEpochDay..endEpochDay) {
                    intakeCountsByMed[intake.medicationId] = (intakeCountsByMed[intake.medicationId] ?: 0) + 1
                }
            }
            snapshot.medications.map { medication ->
                ReportMedicationSummary(
                    id = medication.id,
                    name = medication.name,
                    dosage = medication.dosage,
                    enabled = medication.enabled,
                    activeTimes = medication.times.filter { it.active }.map { it.timeText }.sorted(),
                    intakeCount = intakeCountsByMed[medication.id] ?: 0
                )
            }
        } else {
            emptyList()
        }

        return BpReport(
            period = period,
            generatedAtMillis = generatedAtMillis,
            profile = snapshot.profile.takeIf { options.includeIdentity },
            average = average(records),
            morningAverage = average(allMorning),
            eveningAverage = average(allEvening),
            validDays = dayBuckets.size,
            measurementCount = records.size,
            days = days,
            categoryDays = categoryCounts,
            medications = medications,
            notes = notes,
            template = options.template
        )
    }

    private fun average(records: List<ReportMeasurement>): ReportAverage {
        if (records.isEmpty()) return EMPTY_AVERAGE
        val pressure = SessionStatisticsCalculator.pressureAverage(records, { it.systolic }, { it.diastolic })
        return ReportAverage(
            systolic = pressure?.first,
            diastolic = pressure?.second,
            pulse = SessionStatisticsCalculator.pulseAverage(records) { it.pulse }
        )
    }

    private class DayBucket {
        val all = ArrayList<ReportMeasurement>(4)
        val morning = ArrayList<ReportMeasurement>(2)
        val evening = ArrayList<ReportMeasurement>(2)
        val other = ArrayList<ReportMeasurement>(2)
    }

    private val EMPTY_AVERAGE = ReportAverage(null, null, null)
}
