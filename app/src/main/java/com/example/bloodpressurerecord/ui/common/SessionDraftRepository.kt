package com.example.bloodpressurerecord.ui.common

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

interface SessionDraftRepository {
    /** True for disk-backed implementations whose load/delete must not run on Main thread. */
    val requiresBackgroundIo: Boolean get() = false
    fun load(key: String): Result<SessionFormDraft?>
    fun save(key: String, draft: SessionFormDraft): Result<Unit>
    fun delete(key: String): Result<Unit>
    fun clearAll(): Result<Unit>
}

/** 应用私有目录中的版本化草稿；正式记录仍只写入 Room。 */
class FileSessionDraftRepository(context: Context) : SessionDraftRepository {
    override val requiresBackgroundIo: Boolean = true
    private val directory = File(context.applicationContext.filesDir, DIRECTORY_NAME)

    override fun load(key: String): Result<SessionFormDraft?> = synchronized(fileLock) {
        runCatching {
            val file = draftFile(key)
            val bytes = try {
                AtomicFile(file).readFully()
            } catch (error: FileNotFoundException) {
                if (file.exists() || File(file.path + ".bak").exists()) throw error
                return@runCatching null
            }
            val root = JSONObject(bytes.toString(Charsets.UTF_8))
            require(root.optInt("version") in 1..FORMAT_VERSION) { "不支持的草稿版本" }
            val readingsJson = root.getJSONArray("readings")
            val readings = List(readingsJson.length()) { index ->
                val reading = readingsJson.getJSONObject(index)
                SessionReadingInputUi(
                    systolic = reading.optString("systolic"),
                    diastolic = reading.optString("diastolic"),
                    pulse = reading.optString("pulse")
                )
            }
            val symptomsJson = root.optJSONArray("symptoms") ?: JSONArray()
            SessionFormDraft(
                measuredAtText = root.optString("measuredAtText"),
                scene = root.optString("scene", "清晨"),
                readings = readings.ifEmpty { List(2) { SessionReadingInputUi() } },
                note = root.optString("note"),
                symptoms = buildSet {
                    repeat(symptomsJson.length()) { add(symptomsJson.getString(it)) }
                },
                timePeriod = root.optionalString("timePeriod"),
                symptomNote = root.optionalString("symptomNote"),
                factorNote = root.optionalString("factorNote"),
                sessionId = root.optionalString("sessionId")
            )
        }
    }

    override fun save(key: String, draft: SessionFormDraft): Result<Unit> = synchronized(fileLock) {
        runCatching {
            check(directory.exists() || directory.mkdirs()) { "无法创建草稿目录" }
            val readings = JSONArray().apply {
                draft.readings.forEach { reading ->
                    put(JSONObject().apply {
                        put("systolic", reading.systolic)
                        put("diastolic", reading.diastolic)
                        put("pulse", reading.pulse)
                    })
                }
            }
            val root = JSONObject().apply {
                put("version", FORMAT_VERSION)
                put("measuredAtText", draft.measuredAtText)
                put("scene", draft.scene)
                put("readings", readings)
                put("note", draft.note)
                put("symptoms", JSONArray(draft.symptoms.sorted()))
                put("timePeriod", draft.timePeriod ?: JSONObject.NULL)
                put("symptomNote", draft.symptomNote ?: JSONObject.NULL)
                put("factorNote", draft.factorNote ?: JSONObject.NULL)
                put("sessionId", draft.sessionId ?: JSONObject.NULL)
            }
            val atomicFile = AtomicFile(draftFile(key))
            val output = atomicFile.startWrite()
            try {
                output.write(root.toString().toByteArray(Charsets.UTF_8))
                atomicFile.finishWrite(output)
            } catch (throwable: Throwable) {
                atomicFile.failWrite(output)
                throw throwable
            }
        }
    }

    override fun delete(key: String): Result<Unit> = synchronized(fileLock) {
        runCatching {
            val file = draftFile(key)
            AtomicFile(file).delete()
            check(listOf("", ".bak", ".new").none { File(file.path + it).exists() }) { "无法删除草稿" }
        }
    }

    override fun clearAll(): Result<Unit> = synchronized(fileLock) {
        runCatching {
            if (!directory.exists()) return@runCatching
            directory.listFiles().orEmpty().forEach { file ->
                if (file.isFile && !file.delete()) error("无法清除草稿")
            }
            if (!directory.delete() && directory.exists()) error("无法清除草稿目录")
        }
    }

    private fun draftFile(key: String): File {
        val safeKey = key.replace(Regex("[^A-Za-z0-9._-]"), "_")
        require(safeKey.isNotBlank()) { "草稿标识不能为空" }
        return File(directory, "$safeKey.json")
    }

    private fun JSONObject.optionalString(key: String): String? =
        if (has(key) && !isNull(key)) getString(key) else null

    private companion object {
        val fileLock = Any()
        const val DIRECTORY_NAME = "session_drafts"
        const val FORMAT_VERSION = 2
    }
}
