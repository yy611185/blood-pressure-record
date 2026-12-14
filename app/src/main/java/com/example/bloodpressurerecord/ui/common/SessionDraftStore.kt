package com.example.bloodpressurerecord.ui.common

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

@Immutable
data class SessionFormDraft(
    val measuredAtText: String,
    val scene: String,
    val readings: List<SessionReadingInputUi>,
    val note: String,
    val symptoms: Set<String>,
    val timePeriod: String? = null,
    val symptomNote: String? = null,
    val factorNote: String? = null,
    /** 已保存记录的编辑草稿必须恢复原 session，避免另存为重复记录。 */
    val sessionId: String? = null
)

/** 页面内状态写入 SavedStateHandle；用户明确保存时再提交到独立草稿仓库。 */
class SessionDraftStore(
    private val savedStateHandle: SavedStateHandle,
    private val keyPrefix: String,
    private val repository: SessionDraftRepository? = null
) {
    private var lastSaved: SessionFormDraft? = null

    val hasDiskRepositoryRequiringIo: Boolean
        get() = repository?.requiresBackgroundIo == true

    /** Diff-based save: writes ONLY keys that changed since the previous keystroke. */
    fun save(draft: SessionFormDraft) {
        val prev = lastSaved
        if (prev == draft && savedStateHandle.get<Boolean>(key("present")) == true) return
        if (prev == null || savedStateHandle.get<Boolean>(key("present")) != true) {
            savedStateHandle[key("present")] = true
        }
        if (prev == null || prev.measuredAtText != draft.measuredAtText) {
            savedStateHandle[key("measured_at")] = draft.measuredAtText
        }
        if (prev == null || prev.scene != draft.scene) {
            savedStateHandle[key("scene")] = draft.scene
        }
        if (prev == null || prev.readings != draft.readings) {
            val prevReadings = prev?.readings
            if (prevReadings == null || readingsColumnChanged(prevReadings, draft.readings) { it.systolic }) {
                savedStateHandle[key("systolic")] = ArrayList(draft.readings.map { it.systolic })
            }
            if (prevReadings == null || readingsColumnChanged(prevReadings, draft.readings) { it.diastolic }) {
                savedStateHandle[key("diastolic")] = ArrayList(draft.readings.map { it.diastolic })
            }
            if (prevReadings == null || readingsColumnChanged(prevReadings, draft.readings) { it.pulse }) {
                savedStateHandle[key("pulse")] = ArrayList(draft.readings.map { it.pulse })
            }
        }
        if (prev == null || prev.note != draft.note) {
            savedStateHandle[key("note")] = draft.note
        }
        if (prev == null || prev.symptoms != draft.symptoms) {
            savedStateHandle[key("symptoms")] = ArrayList(draft.symptoms.sorted())
        }
        if (prev == null || prev.timePeriod != draft.timePeriod) {
            savedStateHandle[key("time_period")] = draft.timePeriod
        }
        if (prev == null || prev.symptomNote != draft.symptomNote) {
            savedStateHandle[key("symptom_note")] = draft.symptomNote
        }
        if (prev == null || prev.factorNote != draft.factorNote) {
            savedStateHandle[key("factor_note")] = draft.factorNote
        }
        if (prev == null || prev.sessionId != draft.sessionId) {
            savedStateHandle[key("session_id")] = draft.sessionId
        }
        lastSaved = draft
    }

    private inline fun readingsColumnChanged(
        prev: List<SessionReadingInputUi>,
        next: List<SessionReadingInputUi>,
        selector: (SessionReadingInputUi) -> String
    ): Boolean {
        if (prev.size != next.size) return true
        for (i in prev.indices) {
            if (selector(prev[i]) != selector(next[i])) return true
        }
        return false
    }

    fun restoreFromSavedStateOnly(): SessionFormDraft? {
        if (savedStateHandle.get<Boolean>(key("present")) != true) return null
        val systolic = savedStateHandle.get<ArrayList<String>>(key("systolic")).orEmpty()
        val diastolic = savedStateHandle.get<ArrayList<String>>(key("diastolic")).orEmpty()
        val pulse = savedStateHandle.get<ArrayList<String>>(key("pulse")).orEmpty()
        val count = maxOf(systolic.size, diastolic.size, pulse.size, 2)
        return SessionFormDraft(
            measuredAtText = savedStateHandle[key("measured_at")] ?: "",
            scene = savedStateHandle[key("scene")] ?: "清晨",
            readings = List(count) { index ->
                SessionReadingInputUi(
                    systolic = systolic.getOrNull(index).orEmpty(),
                    diastolic = diastolic.getOrNull(index).orEmpty(),
                    pulse = pulse.getOrNull(index).orEmpty()
                )
            },
            note = savedStateHandle[key("note")] ?: "",
            symptoms = savedStateHandle.get<ArrayList<String>>(key("symptoms")).orEmpty().toSet(),
            timePeriod = savedStateHandle[key("time_period")],
            symptomNote = savedStateHandle[key("symptom_note")],
            factorNote = savedStateHandle[key("factor_note")],
            sessionId = savedStateHandle[key("session_id")]
        ).also { lastSaved = it }
    }

    fun restore(): SessionFormDraft? {
        restoreFromSavedStateOnly()?.let { return it }
        return repository?.load(keyPrefix)?.getOrNull()?.also(::save)
    }

    suspend fun restoreFromDiskAsync(dispatcher: CoroutineDispatcher): SessionFormDraft? {
        val repo = repository ?: return null
        val loaded = withContext(dispatcher) { repo.load(keyPrefix).getOrNull() }
        if (loaded != null) save(loaded)
        return loaded
    }

    fun clearSavedStateOnly() {
        lastSaved = null
        listOf(
            "present",
            "measured_at",
            "scene",
            "systolic",
            "diastolic",
            "pulse",
            "note",
            "symptoms",
            "time_period",
            "symptom_note",
            "factor_note",
            "session_id"
        ).forEach { savedStateHandle.remove<Any>(key(it)) }
    }

    fun clear() {
        clearSavedStateOnly()
        repository?.delete(keyPrefix)
    }

    suspend fun clearDiskAsync(dispatcher: CoroutineDispatcher) {
        val repo = repository ?: return
        withContext(dispatcher) { repo.delete(keyPrefix) }
    }

    fun persist(draft: SessionFormDraft): Result<Unit> {
        save(draft)
        return repository?.save(keyPrefix, draft) ?: Result.success(Unit)
    }

    suspend fun persist(draft: SessionFormDraft, dispatcher: CoroutineDispatcher): Result<Unit> {
        save(draft)
        return withContext(dispatcher) { repository?.save(keyPrefix, draft) ?: Result.success(Unit) }
    }

    private fun key(suffix: String): String = "$keyPrefix.$suffix"
}
