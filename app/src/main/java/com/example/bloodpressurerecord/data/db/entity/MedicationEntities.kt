package com.example.bloodpressurerecord.data.db.entity

import androidx.room.Entity
import androidx.room.ColumnInfo
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** 一种药品：名称 + 每次服用数量（如“1片”）。 */
@Entity(tableName = "medications")
data class MedicationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val dosage: String,
    val enabled: Boolean = true,
    val createdAt: Long
)

/** 药品的一个每日服药时间点（一种药可配置早/中/晚多个时间）。 */
@Entity(
    tableName = "medication_times",
    foreignKeys = [
        ForeignKey(
            entity = MedicationEntity::class,
            parentColumns = ["id"],
            childColumns = ["medicationId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("medicationId")]
)
data class MedicationTimeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val medicationId: Long,
    /** "HH:mm"，与晨晚提醒时间的存储格式一致。 */
    val timeText: String,
    /** 停用时间点保留历史关联，不再用于当前计划和提醒。 */
    @ColumnInfo(defaultValue = "1") val active: Boolean = true
)

/**
 * 每日服药勾选历史：某个服药时间点在某一天被勾选“已服”。
 * 修改计划只停用时间点，保留历史；明确删除药品或清空数据时才级联清理。
 */
@Entity(
    tableName = "medication_intake_logs",
    foreignKeys = [
        ForeignKey(
            entity = MedicationTimeEntity::class,
            parentColumns = ["id"],
            childColumns = ["timeId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["timeId", "epochDay"], unique = true),
        Index(
            name = "index_medication_intake_logs_epochDay_timeId_id",
            value = ["epochDay", "timeId", "id"]
        ),
        Index(
            name = "index_medication_intake_logs_medicationId_epochDay_timeId_id",
            value = ["medicationId", "epochDay", "timeId", "id"]
        )
    ]
)
data class MedicationIntakeLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val medicationId: Long,
    val timeId: Long,
    /** LocalDate.toEpochDay()，本地时区的自然日。 */
    val epochDay: Long,
    /** 勾选时刻（epoch 毫秒）。 */
    val takenAt: Long
)
