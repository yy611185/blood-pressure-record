package com.example.bloodpressurerecord.ui.report

import com.example.bloodpressurerecord.domain.report.BpReport
import com.example.bloodpressurerecord.domain.report.ReportLayoutPlan
import com.example.bloodpressurerecord.domain.report.ReportLayoutPlanner
import com.example.bloodpressurerecord.export.report.PdfReportRenderer
import com.example.bloodpressurerecord.export.report.ReportCache
import com.example.bloodpressurerecord.export.report.ReportTheme
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

data class ReportArtifact(val file: File, val plan: ReportLayoutPlan, val cacheGeneration: Long = 0L)

/** 可替换的生成边界，ViewModel 测试不需要 Canvas、Room 或 Android Context。 */
interface ReportGenerator {
    val generation: Long get() = 0L
    suspend fun generate(report: BpReport, expectedGeneration: Long = generation): ReportArtifact
    fun discard(artifact: ReportArtifact)
    fun cleanup()
}

class DefaultReportGenerator(
    private val renderer: PdfReportRenderer,
    private val cache: ReportCache
) : ReportGenerator {
    override val generation: Long get() = cache.generation

    override suspend fun generate(report: BpReport, expectedGeneration: Long): ReportArtifact {
        var pendingFile: File? = null
        try {
            return withContext(Dispatchers.IO) {
                val taskContext = currentCoroutineContext()
                val plan = ReportLayoutPlanner.plan(report, ReportTheme.layoutSpec, renderer.textMetrics())
                val file = cache.create(report.period, expectedGeneration)
                pendingFile = file
                renderer.render(plan, file, isCancelled = {
                    !taskContext.isActive || cache.generation != expectedGeneration
                })
                ReportArtifact(file, plan, expectedGeneration)
            }
        } catch (error: Throwable) {
            pendingFile?.let(cache::discard)
            throw error
        }
    }

    override fun discard(artifact: ReportArtifact) = cache.discard(artifact.file)
    override fun cleanup() = cache.cleanup()
}
