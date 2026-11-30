package com.unpackr.util

import android.content.Context
import com.unpackr.engine.source.FastestServerResolver
import com.unpackr.engine.source.RemoteProbeResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class DownloadStatus {
    PREPARING,
    DOWNLOADING,
    PAUSED,
    SAVING,
    COMPLETED,
    FAILED
}

data class ActiveDownloadTask(
    val id: String,
    val fileName: String,
    val originalUrl: String,
    val resolvedUrl: String,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long = 0L,
    val status: DownloadStatus = DownloadStatus.PREPARING,
    val errorMessage: String? = null,
    val supportsResume: Boolean = true
) {
    val progressFraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * In-app multi-stream resumable ROM downloader using [FastestServerResolver] and saving
 * finished files directly into `/sdcard/Download/Unpackr/` via [PublicDownloadsHelper].
 */
class RomDownloader(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onDownloadFinished: () -> Unit
) {
    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"
        private const val MIN_SIZE_FOR_MULTI_STREAM = 8L * 1024L * 1024L
        private const val SEGMENT_COUNT = 4
    }

    private val _tasks = MutableStateFlow<List<ActiveDownloadTask>>(emptyList())
    val tasks = _tasks.asStateFlow()

    private val activeJobs = ConcurrentHashMap<String, Job>()

    suspend fun probeRemoteDownload(url: String): RemoteProbeResult {
        return FastestServerResolver.probeAndSelectFastest(url)
    }

    fun startDownload(
        originalUrl: String,
        resolvedUrl: String,
        fileName: String,
        totalBytes: Long,
        supportsResume: Boolean
    ): String {
        // Avoid duplicating an already active download of the same URL
        val existing = _tasks.value.firstOrNull {
            it.originalUrl == originalUrl &&
                it.status in setOf(DownloadStatus.PREPARING, DownloadStatus.DOWNLOADING, DownloadStatus.PAUSED, DownloadStatus.SAVING)
        }
        if (existing != null) {
            if (existing.status == DownloadStatus.PAUSED) {
                resumeDownload(existing.id)
            }
            return existing.id
        }

        val id = UUID.randomUUID().toString().take(8)
        val task = ActiveDownloadTask(
            id = id,
            fileName = fileName,
            originalUrl = originalUrl,
            resolvedUrl = resolvedUrl,
            downloadedBytes = 0L,
            totalBytes = totalBytes,
            status = DownloadStatus.DOWNLOADING,
            supportsResume = supportsResume
        )
        _tasks.value = listOf(task) + _tasks.value
        launchTaskJob(task)
        return id
    }

    fun pauseDownload(taskId: String) {
        activeJobs.remove(taskId)?.cancel()
        updateTask(taskId) {
            it.copy(
                status = DownloadStatus.PAUSED,
                speedBytesPerSec = 0L,
                etaSeconds = 0L
            )
        }
    }

    fun resumeDownload(taskId: String) {
        val current = _tasks.value.firstOrNull { it.id == taskId } ?: return
        if (current.status == DownloadStatus.DOWNLOADING || current.status == DownloadStatus.SAVING) return

        val resumed = current.copy(
            status = DownloadStatus.DOWNLOADING,
            errorMessage = null,
            speedBytesPerSec = 0L
        )
        updateTask(taskId) { resumed }
        launchTaskJob(resumed)
    }

    fun cancelDownload(taskId: String) {
        activeJobs.remove(taskId)?.cancel()
        _tasks.value = _tasks.value.filterNot { it.id == taskId }
        scope.launch(Dispatchers.IO) {
            stagingDir(taskId).deleteRecursively()
        }
    }

    fun dismissTask(taskId: String) {
        activeJobs.remove(taskId)?.cancel()
        _tasks.value = _tasks.value.filterNot { it.id == taskId }
        scope.launch(Dispatchers.IO) {
            stagingDir(taskId).deleteRecursively()
        }
    }

    private fun stagingDir(taskId: String): File {
        return File(context.cacheDir, "dl_staging_$taskId").apply { mkdirs() }
    }

    private fun launchTaskJob(initialTask: ActiveDownloadTask) {
        activeJobs.remove(initialTask.id)?.cancel()

        val job = scope.launch(Dispatchers.IO) {
            val dir = stagingDir(initialTask.id)
            val segmentsCount = if (initialTask.supportsResume && initialTask.totalBytes >= MIN_SIZE_FOR_MULTI_STREAM) {
                SEGMENT_COUNT
            } else {
                1
            }
            val ranges = computeSegmentRanges(initialTask.totalBytes, segmentsCount)
            val segFiles = ranges.indices.map { idx -> File(dir, "seg_$idx.part") }

            // If server doesn't support Range resume, reset segment 0 cleanly
            if (!initialTask.supportsResume && segFiles.first().exists()) {
                segFiles.first().delete()
            }

            val totalDownloadedCounter = AtomicLong(segFiles.sumOf { if (it.exists()) it.length() else 0L })

            val speedJob = launch {
                var lastBytes = totalDownloadedCounter.get()
                var lastTime = System.currentTimeMillis()
                while (isActive) {
                    delay(400)
                    val now = System.currentTimeMillis()
                    val currentBytes = totalDownloadedCounter.get()
                    val dtMs = (now - lastTime).coerceAtLeast(1L)
                    val speed = ((currentBytes - lastBytes).coerceAtLeast(0L) * 1000L) / dtMs
                    val remaining = (initialTask.totalBytes - currentBytes).coerceAtLeast(0L)
                    val eta = if (speed > 0L) remaining / speed else 0L
                    updateTask(initialTask.id) { task ->
                        if (task.status == DownloadStatus.DOWNLOADING) {
                            task.copy(
                                downloadedBytes = currentBytes,
                                speedBytesPerSec = speed,
                                etaSeconds = eta
                            )
                        } else {
                            task
                        }
                    }
                    lastBytes = currentBytes
                    lastTime = now
                }
            }

            try {
                coroutineScope {
                    ranges.mapIndexed { idx, (start, end) ->
                        async(Dispatchers.IO) {
                            downloadSegment(
                                url = initialTask.resolvedUrl,
                                segFile = segFiles[idx],
                                rangeStart = start,
                                rangeEnd = end,
                                supportsRange = initialTask.supportsResume,
                                totalCounter = totalDownloadedCounter
                            )
                        }
                    }.awaitAll()
                }
                speedJob.cancel()

                updateTask(initialTask.id) {
                    it.copy(
                        downloadedBytes = it.totalBytes.coerceAtLeast(totalDownloadedCounter.get()),
                        status = DownloadStatus.SAVING,
                        speedBytesPerSec = 0L,
                        etaSeconds = 0L
                    )
                }

                PublicDownloadsHelper.exportSegmentsToPublicDownloads(
                    context = context,
                    segmentFiles = segFiles,
                    targetFileName = initialTask.fileName
                )
                dir.deleteRecursively()

                updateTask(initialTask.id) {
                    it.copy(
                        downloadedBytes = it.totalBytes,
                        status = DownloadStatus.COMPLETED,
                        speedBytesPerSec = 0L,
                        etaSeconds = 0L
                    )
                }
                onDownloadFinished()
            } catch (ce: CancellationException) {
                speedJob.cancel()
                throw ce
            } catch (e: Exception) {
                speedJob.cancel()
                updateTask(initialTask.id) {
                    it.copy(
                        downloadedBytes = totalDownloadedCounter.get(),
                        status = DownloadStatus.FAILED,
                        speedBytesPerSec = 0L,
                        etaSeconds = 0L,
                        errorMessage = e.message ?: "Download failed"
                    )
                }
            }
        }
        activeJobs[initialTask.id] = job
    }

    private fun computeSegmentRanges(totalBytes: Long, segments: Int): List<Pair<Long, Long>> {
        if (segments <= 1 || totalBytes <= 0L) {
            return listOf(0L to (totalBytes - 1L).coerceAtLeast(0L))
        }
        val chunk = totalBytes / segments
        return (0 until segments).map { i ->
            val start = i * chunk
            val end = if (i == segments - 1) totalBytes - 1 else ((i + 1) * chunk) - 1
            start to end
        }
    }

    private suspend fun downloadSegment(
        url: String,
        segFile: File,
        rangeStart: Long,
        rangeEnd: Long,
        supportsRange: Boolean,
        totalCounter: AtomicLong
    ) = coroutineScope {
        val alreadyWritten = if (segFile.exists()) segFile.length() else 0L
        val resumeFrom = rangeStart + alreadyWritten
        if (supportsRange && rangeEnd >= rangeStart && resumeFrom > rangeEnd) {
            return@coroutineScope
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)

        if (supportsRange && rangeEnd >= rangeStart) {
            reqBuilder.header("Range", "bytes=$resumeFrom-$rangeEnd")
        }

        FastestServerResolver.sharedClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 206) {
                throw IOException("Server returned HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IOException("Empty response stream")
            val append = supportsRange && resp.code == 206 && alreadyWritten > 0L

            if (!append && alreadyWritten > 0L) {
                totalCounter.addAndGet(-alreadyWritten)
                segFile.delete()
            }

            FileOutputStream(segFile, append).use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(128 * 1024)
                    while (isActive) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                        totalCounter.addAndGet(read.toLong())
                    }
                    out.flush()
                }
            }
        }
    }

    private fun updateTask(taskId: String, transform: (ActiveDownloadTask) -> ActiveDownloadTask) {
        _tasks.value = _tasks.value.map { if (it.id == taskId) transform(it) else it }
    }
}
