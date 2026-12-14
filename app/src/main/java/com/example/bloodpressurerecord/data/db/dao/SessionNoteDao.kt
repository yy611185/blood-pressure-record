package com.example.bloodpressurerecord.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.example.bloodpressurerecord.data.db.entity.SessionNoteEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SessionNoteDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(note: SessionNoteEntity)

    @Query("DELETE FROM session_notes WHERE sessionId = :sessionId")
    suspend fun deleteBySessionId(sessionId: String)

    @Query("DELETE FROM session_notes")
    suspend fun deleteAll()

    @Query(
        """
        INSERT OR REPLACE INTO session_notes (
            sessionId, measuredAt, avgSystolic, avgDiastolic, note, symptomNote, factorNote
        )
        SELECT id, measuredAt, avgSystolic, avgDiastolic, note, symptomNote, factorNote
        FROM measurement_sessions
        WHERE note IS NOT NULL OR symptomNote IS NOT NULL OR factorNote IS NOT NULL
        """
    )
    suspend fun backfillFromSessions()

    @Query(
        """
        SELECT sessionId AS id, measuredAt, avgSystolic, avgDiastolic, note, symptomNote, factorNote
        FROM session_notes
        WHERE COALESCE(note, '') LIKE :pattern ESCAPE '\'
           OR COALESCE(symptomNote, '') LIKE :pattern ESCAPE '\'
           OR COALESCE(factorNote, '') LIKE :pattern ESCAPE '\'
        ORDER BY measuredAt DESC, sessionId ASC
        LIMIT :limit
        """
    )
    fun observeSearchResults(pattern: String, limit: Int = 50): Flow<List<NoteSearchResultRow>>

    @Query(
        """
        SELECT sessionId AS id, measuredAt, avgSystolic, avgDiastolic, note, symptomNote, factorNote
        FROM session_notes
        WHERE (measuredAt < :beforeMeasuredAt
               OR (measuredAt = :beforeMeasuredAt AND sessionId > :afterIdAtCursor))
          AND (COALESCE(note, '') LIKE :pattern ESCAPE '\'
               OR COALESCE(symptomNote, '') LIKE :pattern ESCAPE '\'
               OR COALESCE(factorNote, '') LIKE :pattern ESCAPE '\')
        ORDER BY measuredAt DESC, sessionId ASC
        LIMIT :limit
        """
    )
    suspend fun searchResultsPage(
        pattern: String,
        beforeMeasuredAt: Long,
        afterIdAtCursor: String,
        limit: Int = 50
    ): List<NoteSearchResultRow>
}
