package com.example.bloodpressurerecord.export.report

import com.example.bloodpressurerecord.domain.report.ReportPeriod
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.time.format.DateTimeFormatter
import java.util.UUID

/** Owns only reports/, never other cache entries. Shared exports remain readable for 24 hours. */
class ReportCache(
    private val root: File,
    private val revokePdf: (File) -> Unit = {},
    private val nowMillis: () -> Long = System::currentTimeMillis
) {
    @Volatile
    internal var generation = 0L
        private set

    private val activeDirectories = mutableSetOf<File>()

    @Synchronized
    fun create(period: ReportPeriod, expectedGeneration: Long = generation): File {
        check(expectedGeneration == generation) { "Report cache was cleared" }
        check(root.mkdirs() || root.isDirectory)
        val directory = File(root, UUID.randomUUID().toString())
        check(directory.mkdir())
        activeDirectories += directory.canonicalFile
        val formatter = DateTimeFormatter.BASIC_ISO_DATE
        return File(directory, "血压报告_${period.startDate.format(formatter)}-${period.endDate.format(formatter)}.pdf")
    }

    /** Clears even recently shared reports. The tree walk never follows symbolic links. */
    @Synchronized
    fun clearAll(revokePdf: (File) -> Unit = this.revokePdf) {
        generation++
        activeDirectories.clear()
        deleteTree(root.toPath(), revokePdf)
    }

    private fun deleteTree(cachePath: Path, revokePdf: (File) -> Unit) {
        if (Files.notExists(cachePath, LinkOption.NOFOLLOW_LINKS)) return
        var revokeFailure: Exception? = null
        Files.walkFileTree(cachePath, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                if (attributes.isRegularFile && file.toFile().extension.equals("pdf", ignoreCase = true)) {
                    try {
                        revokePdf(file.toFile())
                    } catch (error: Exception) {
                        revokeFailure = error
                    }
                }
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(directory: Path, error: IOException?): FileVisitResult {
                if (error != null) throw error
                Files.deleteIfExists(directory)
                return FileVisitResult.CONTINUE
            }
        })
        revokeFailure?.let { throw it }
    }

    @Synchronized
    fun markShared(file: File, launch: () -> Unit = {}) {
        val directory = ownedDirectory(file)
        check(file.isFile)
        val marker = File(directory, SHARED_MARKER)
        val previous = marker.takeIf { it.isFile }?.readText()
        marker.writeText(nowMillis().toString())
        try {
            launch()
        } catch (error: Exception) {
            runCatching {
                if (previous == null) Files.deleteIfExists(marker.toPath()) else marker.writeText(previous)
            }
            throw error
        }
    }

    @Synchronized
    fun discard(file: File) {
        val directory = ownedDirectory(file)
        activeDirectories.remove(directory)
        if (!File(directory, SHARED_MARKER).exists()) deleteTree(directory.toPath()) {}
    }

    @Synchronized
    fun cleanup() {
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        val current = nowMillis()
        root.listFiles()?.forEach { directory ->
            val path = directory.toPath()
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) ||
                directory.canonicalFile in activeDirectories
            ) return@forEach
            val marker = File(directory, SHARED_MARKER)
            val touchedAt = if (Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                marker.readText().toLongOrNull() ?: marker.lastModified()
            } else directory.lastModified()
            if (current >= touchedAt && current - touchedAt >= RETENTION_MILLIS) {
                deleteTree(path, revokePdf)
            }
        }
    }

    private fun ownedDirectory(file: File): File {
        val directory = file.canonicalFile.parentFile
        require(directory != null && directory.parentFile == root.canonicalFile) { "Invalid report cache path" }
        return directory
    }

    companion object {
        const val RETENTION_MILLIS = 24L * 60 * 60 * 1000
        private const val SHARED_MARKER = ".shared"
    }
}
