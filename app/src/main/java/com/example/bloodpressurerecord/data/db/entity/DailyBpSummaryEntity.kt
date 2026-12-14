package com.example.bloodpressurerecord.data.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 按本地自然日（epochDay）物化的血压统计表：
 * - 支撑首页 365 天连续打卡（O(streak <= 366)）、历史月历（<=31 行）、趋势 DAILY 与洞察统计；
 * - 保存精确整数求和（Long）与分项计数，保证与从原始会话重算的均值/极值/分级统计完全一致；
 * - 依赖 [SummaryMetaEntity] 记录当前物化时区与会话修订号，时区变化或批量导入后自动重建。
 */
@Entity(tableName = "daily_bp_summary")
data class DailyBpSummaryEntity(
    @PrimaryKey val epochDay: Long,
    val sessionCount: Int,
    val sumSystolic: Long,
    val sumDiastolic: Long,
    val sumPulse: Long,
    val pulseCount: Int,
    val minSystolic: Int,
    val maxSystolic: Int,
    val minDiastolic: Int,
    val maxDiastolic: Int,
    val minPulse: Int?,
    val maxPulse: Int?,
    val highRiskCount: Int,
    val noteSessionCount: Int,
    val firstMeasuredAt: Long,
    val lastMeasuredAt: Long,
    val morningCount: Int,
    val morningSumSystolic: Long,
    val morningSumDiastolic: Long,
    val eveningCount: Int,
    val eveningSumSystolic: Long,
    val eveningSumDiastolic: Long,
    val daytimeCount: Int,
    val daytimeSumSystolic: Long,
    val daytimeSumDiastolic: Long,
    val nighttimeCount: Int,
    val nighttimeSumSystolic: Long,
    val nighttimeSumDiastolic: Long,
    val countLow: Int,
    val countNormal: Int,
    val countHighNormal: Int,
    val countStage1: Int,
    val countStage2: Int,
    val countStage3: Int,
    val highestSessionId: String,
    val highestMeasuredAt: Long,
    val highestSystolic: Int,
    val highestDiastolic: Int,
    val highestPulse: Int?,
    val highestCategory: String,
    val highestContainsHighRisk: Boolean,
    val lowestSessionId: String,
    val lowestMeasuredAt: Long,
    val lowestSystolic: Int,
    val lowestDiastolic: Int,
    val lowestPulse: Int?,
    val lowestCategory: String,
    val lowestContainsHighRisk: Boolean
)

/**
 * 物化汇总元数据（单行键值，如当前时区 zone_id、触发器写入的 sessions_rev、已同步的 summary_rev）。
 */
@Entity(tableName = "summary_meta")
data class SummaryMetaEntity(
    @PrimaryKey val key: String,
    val value: String
)
