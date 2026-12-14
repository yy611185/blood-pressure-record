package com.example.bloodpressurerecord.data.db.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 仅保存存在备注/症状/影响因素文本的紧凑侧表（按 measuredAt DESC, sessionId ASC 建索引）：
 * - 跳过 80–95% 无备注记录，配合 keyset 分页与 LIMIT 50 避免全表扫描与临时 B-Tree；
 * - 100% 保留单字及多字 CJK LIKE 子串精确语义，兼容 API 26+。
 */
@Entity(
    tableName = "session_notes",
    foreignKeys = [
        ForeignKey(
            entity = MeasurementSessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(
            name = "index_session_notes_measuredAt_covering",
            value = [
                "measuredAt",
                "sessionId",
                "avgSystolic",
                "avgDiastolic",
                "note",
                "symptomNote",
                "factorNote"
            ],
            orders = [
                Index.Order.DESC,
                Index.Order.ASC,
                Index.Order.ASC,
                Index.Order.ASC,
                Index.Order.ASC,
                Index.Order.ASC,
                Index.Order.ASC
            ]
        )
    ]
)
data class SessionNoteEntity(
    @PrimaryKey val sessionId: String,
    val measuredAt: Long,
    val avgSystolic: Int,
    val avgDiastolic: Int,
    val note: String?,
    val symptomNote: String?,
    val factorNote: String?
)
