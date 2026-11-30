package com.unpackr.ui.viewmodel

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.unpackr.engine.detector.FormatDetector
import com.unpackr.engine.handler.FirmwareHandler
import com.unpackr.engine.model.EncryptedFormatException
import com.unpackr.engine.model.ExtractedFile
import com.unpackr.engine.model.ExtractionEvent
import com.unpackr.engine.model.ExtractionOptions
import com.unpackr.engine.model.FirmwareInfo
import com.unpackr.engine.model.FormatMatch
import com.unpackr.engine.model.PartitionEntry
import com.unpackr.engine.model.UnpackrException
import com.unpackr.engine.source.FileChannelSource
import com.unpackr.engine.source.FirmwareSource
import com.unpackr.service.ExtractionService
import com.unpackr.service.ExtractionStateHolder
import com.unpackr.util.PublicDownloadsHelper
import com.unpackr.util.RomDownloader
import com.unpackr.util.StorageHelper
import com.unpackr.util.UnpackrPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream

sealed class ScreenState {
    data object Home : ScreenState()
    data class Detected(
        val info: FirmwareInfo,
        val match: FormatMatch,
        val isRemoteUrl: Boolean = false,
        val remoteUrl: String? = null,
        val remoteFileName: String? = null,
        val remoteFileSize: Long = 0L
    ) : ScreenState()
    data class Extracting(val currentPartition: String, val progress: Float, val speed: Long, val etaSeconds: Long) : ScreenState()
    data class Result(val successful: List<ExtractedFile>, val failed: Map<String, String>, val durationMs: Long) : ScreenState()
    data class Unsupported(val title: String, val reason: String, val solution: String, val technical: String?) : ScreenState()
    data object Settings : ScreenState()
}

data class RecentFirmwareItem(
    val name: String,
    val uriString: String,
    val sizeBytes: Long,
    val detectedFormat: String
)

data class DownloadedFileItem(
    val name: String,
    val file: File,
    val sizeBytes: Long,
    val lastModified: Long,
    val contentUri: Uri? = null,
    val displayLocation: String = PublicDownloadsHelper.PUBLIC_DISPLAY_DIR
)

data class StorageWarningState(
    val title: String,
    val message: String,
    val requiredBytes: Long,
    val availableBytes: Long,
    val canProceedAnyway: Boolean,
    val onProceed: (() -> Unit)? = null
)

class UnpackrViewModel(application: Application) : AndroidViewModel(application) {

    private val detector = FormatDetector()
    private val prefs = UnpackrPreferences(application)
    private var currentSource: FirmwareSource? = null
    private var currentHandler: FirmwareHandler? = null
    private var currentPfd: ParcelFileDescriptor? = null
    private var currentArchiveName: String = "extracted"
    private var inspectJob: Job? = null

    private val romDownloader = RomDownloader(
        context = application,
        scope = viewModelScope,
        onDownloadFinished = { refreshDownloadedFiles() }
    )
    val activeDownloads = romDownloader.tasks

    private val _screenState = MutableStateFlow<ScreenState>(ScreenState.Home)
    val screenState = _screenState.asStateFlow()

    private val _mainTab = MutableStateFlow(0) // 0: Home, 1: History, 2: Downloads
    val mainTab = _mainTab.asStateFlow()

    private val _downloadedFiles = MutableStateFlow<List<DownloadedFileItem>>(emptyList())
    val downloadedFiles = _downloadedFiles.asStateFlow()

    private val _selectedPartitions = MutableStateFlow<Set<String>>(emptySet())
    val selectedPartitions = _selectedPartitions.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery = _searchQuery.asStateFlow()

    private val _options = MutableStateFlow(ExtractionOptions())
    val options = _options.asStateFlow()

    private val _recentItems = MutableStateFlow<List<RecentFirmwareItem>>(emptyList())
    val recentItems = _recentItems.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading = _isLoading.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage = _errorMessage.asStateFlow()

    private val _storageWarning = MutableStateFlow<StorageWarningState?>(null)
    val storageWarning = _storageWarning.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            _recentItems.value = prefs.loadRecentItems()
            _options.value = prefs.loadExtractionOptions()
        }
        refreshDownloadedFiles()
    }

    fun setMainTab(tab: Int) {
        _mainTab.value = tab
        if (tab == 2) {
            refreshDownloadedFiles()
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun togglePartition(name: String) {
        val current = _selectedPartitions.value.toMutableSet()
        if (current.contains(name)) {
            current.remove(name)
        } else {
            current.add(name)
        }
        _selectedPartitions.value = current
    }

    fun selectAll(partitions: List<PartitionEntry>) {
        _selectedPartitions.value = partitions.map { it.name }.toSet()
    }

    fun deselectAll() {
        _selectedPartitions.value = emptySet()
    }

    fun selectCommon(partitions: List<PartitionEntry>) {
        _selectedPartitions.value = partitions.filter { it.isCommon }.map { it.name }.toSet()
    }

    fun selectSystem(partitions: List<PartitionEntry>) {
        val systemPrefixes = listOf("system", "vendor", "product", "system_ext", "odm")
        _selectedPartitions.value = partitions
            .filter { p -> systemPrefixes.any { p.name.startsWith(it, ignoreCase = true) } }
            .map { it.name }
            .toSet()
    }

    fun updateOptions(newOptions: ExtractionOptions) {
        _options.value = newOptions
        viewModelScope.launch(Dispatchers.IO) {
            prefs.saveExtractionOptions(newOptions)
        }
    }

    fun navigateTo(screen: ScreenState) {
        _screenState.value = screen
    }

    fun loadRecentItem(item: RecentFirmwareItem) {
        val raw = item.uriString.trim()
        when {
            raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true) -> {
                loadFirmwareUrl(raw)
            }
            raw.startsWith("content://", ignoreCase = true) -> {
                loadFirmwareUri(Uri.parse(raw))
            }
            else -> {
                val path = if (raw.startsWith("file://", ignoreCase = true)) {
                    Uri.parse(raw).path ?: raw.removePrefix("file://")
                } else {
                    raw
                }
                val file = File(path)
                if (file.exists() && file.canRead()) {
                    loadLocalFileDirect(file)
                } else {
                    val mediaUri = PublicDownloadsHelper.findPublicDownloadUriByName(getApplication(), file.name)
                    if (mediaUri != null) {
                        loadFirmwareUri(mediaUri)
                    } else {
                        _errorMessage.value = "File no longer exists or is inaccessible: ${item.name}"
                    }
                }
            }
        }
    }

    fun openDownloadedFile(item: DownloadedFileItem) {
        if (item.file.exists() && item.file.canRead()) {
            loadLocalFileDirect(item.file)
        } else if (item.contentUri != null) {
            loadFirmwareUri(item.contentUri)
        } else {
            val mediaUri = PublicDownloadsHelper.findPublicDownloadUriByName(getApplication(), item.name)
            if (mediaUri != null) {
                loadFirmwareUri(mediaUri)
            } else {
                _errorMessage.value = "Unable to open ${item.name}. File may have been moved or deleted."
            }
        }
    }

    fun cancelInspection() {
        inspectJob?.cancel()
        inspectJob = null
        try {
            currentSource?.close()
            currentPfd?.close()
        } catch (_: Exception) {
        }
        currentSource = null
        currentPfd = null
        _isLoading.value = false
    }

    fun dismissStorageWarning() {
        _storageWarning.value = null
    }

    fun pauseDownload(taskId: String) = romDownloader.pauseDownload(taskId)
    fun resumeDownload(taskId: String) = romDownloader.resumeDownload(taskId)
    fun cancelDownload(taskId: String) = romDownloader.cancelDownload(taskId)
    fun dismissDownload(taskId: String) = romDownloader.dismissTask(taskId)

    fun loadFirmwareUri(uri: Uri) {
        if (uri.scheme == null || uri.scheme == "file") {
            val filePath = uri.path ?: uri.toString()
            loadLocalFileDirect(File(filePath))
            return
        }

        inspectJob?.cancel()
        inspectJob = viewModelScope.launch {
            _isLoading.value = true
            _errorMessage.value = null

            withContext(Dispatchers.IO) {
                try {
                    val context = getApplication<Application>()
                    try {
                        context.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    } catch (_: Exception) {
                        // Provider may not support persistable permissions; still readable in current session
                    }

                    val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                        ?: throw UnpackrException("Failed to open file descriptor for the selected file")

                    currentPfd?.close()
                    currentSource?.close()

                    currentPfd = pfd
                    val channel = FileInputStream(pfd.fileDescriptor).channel
                    val source = FileChannelSource(channel, closeChannelOnClose = false)
                    currentSource = source

                    processSource(source, getFileName(context, uri) ?: "firmware.bin", uri.toString())
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: EncryptedFormatException) {
                    _screenState.value = ScreenState.Unsupported(
                        title = e.vendorFormat,
                        reason = e.message,
                        solution = e.solution,
                        technical = e.technicalDetails
                    )
                } catch (_: SecurityException) {
                    _errorMessage.value = "Permission for this file expired. Please re-select it using Open Local File."
                } catch (e: Exception) {
                    _errorMessage.value = e.message ?: "Failed to inspect local firmware file"
                } finally {
                    _isLoading.value = false
                }
            }
        }
    }

    /**
     * Inspects a remote firmware archive directly via HTTP Range requests without requiring
     * downloading the full multi-gigabyte package first.
     */
    fun loadFirmwareUrl(url: String) {
        val trimmed = url.trim()
        if (trimmed.isBlank() || (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true))) {
            _errorMessage.value = "Please provide a valid HTTP or HTTPS URL to an archive."
            return
        }

        val cleanPath = trimmed.substringBefore('?').substringBefore('#').lowercase()
        if (cleanPath.endsWith(".tgz") || cleanPath.endsWith(".tar.gz") || cleanPath.endsWith(".tar") || cleanPath.endsWith(".tar.md5")) {
            _errorMessage.value = "Remote URL inspection only supports OTA and Recovery .zip archives (due to random-seek central directory indexing). For Fastboot .tgz archives, please use the Downloads tab to download directly to /sdcard/Download/Unpackr before unpacking."
            return
        }

        inspectJob?.cancel()
        inspectJob = viewModelScope.launch {
            _isLoading.value = true
            _errorMessage.value = null

            withContext(Dispatchers.IO) {
                try {
                    currentPfd?.close()
                    currentSource?.close()

                    val httpSource = com.unpackr.engine.source.HttpFirmwareSource(trimmed)
                    currentSource = httpSource

                    if (!com.unpackr.engine.zip.ZipReader.isZip(httpSource)) {
                        throw IllegalArgumentException("Remote URL inspection only supports .zip archives (OTA payload.bin / .new.dat.br). Non-zip formats cannot be indexed selectively over HTTP range requests.")
                    }

                    processSource(httpSource, httpSource.fileName, trimmed)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: EncryptedFormatException) {
                    _screenState.value = ScreenState.Unsupported(
                        title = e.vendorFormat,
                        reason = e.message,
                        solution = e.solution,
                        technical = e.technicalDetails
                    )
                } catch (e: Exception) {
                    val rawMsg = e.message ?: "General Error"
                    val userFriendlyMsg = if (rawMsg.isBlank() || rawMsg.toIntOrNull() != null || rawMsg.startsWith("-")) {
                        "Failed to read firmware package ($rawMsg). Please verify that the direct link is still accessible."
                    } else {
                        rawMsg
                    }
                    _errorMessage.value = userFriendlyMsg
                } finally {
                    _isLoading.value = false
                }
            }
        }
    }

    private suspend fun processSource(source: FirmwareSource, fileName: String, uriString: String) {
        currentArchiveName = fileName
        val match = detector.detect(source)
        currentHandler = match.handler

        if (match.isEncrypted) {
            _screenState.value = ScreenState.Unsupported(
                title = match.formatName,
                reason = match.details,
                solution = "Vendor-proprietary encrypted archives cannot be unpacked on-device without cryptographic keys.",
                technical = "Brand: ${match.brandHint ?: "Vendor proprietary"}"
            )
            return
        }

        val info = match.handler.inspect(source)

        // No partition pre-filter or bias: user chooses partitions cleanly
        _selectedPartitions.value = emptySet()

        // Update and persist recents across app restarts
        val baseRecents = _recentItems.value.ifEmpty { prefs.loadRecentItems() }
        val updatedRecents = baseRecents.toMutableList()
        updatedRecents.removeAll { it.uriString == uriString || (it.name == fileName && it.sizeBytes == source.size) }
        updatedRecents.add(
            0,
            RecentFirmwareItem(
                name = fileName,
                uriString = uriString,
                sizeBytes = source.size,
                detectedFormat = match.formatName
            )
        )
        val finalRecents = updatedRecents.take(15)
        _recentItems.value = finalRecents
        prefs.saveRecentItems(finalRecents)

        val isRemote = source is com.unpackr.engine.source.HttpFirmwareSource
        val httpSource = source as? com.unpackr.engine.source.HttpFirmwareSource

        _screenState.value = ScreenState.Detected(
            info = info,
            match = match,
            isRemoteUrl = isRemote,
            remoteUrl = httpSource?.url,
            remoteFileName = httpSource?.fileName ?: fileName,
            remoteFileSize = source.size
        )
    }

    fun getUnpackrDownloadDir(): File = PublicDownloadsHelper.getPublicUnpackrDir()

    fun refreshDownloadedFiles() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                _downloadedFiles.value = PublicDownloadsHelper.listPublicDownloads(getApplication())
            } catch (_: Exception) {
                _downloadedFiles.value = emptyList()
            }
        }
    }

    fun deleteDownloadedFile(item: DownloadedFileItem, onDone: ((Boolean) -> Unit)? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            val success = PublicDownloadsHelper.deletePublicDownload(getApplication(), item)
            refreshDownloadedFiles()
            withContext(Dispatchers.Main) {
                onDone?.invoke(success)
            }
        }
    }

    fun deleteRecentItems(uriStrings: Set<String>) {
        if (uriStrings.isEmpty()) return
        val updated = _recentItems.value.filterNot { it.uriString in uriStrings }
        _recentItems.value = updated
        viewModelScope.launch(Dispatchers.IO) {
            prefs.saveRecentItems(updated)
        }
    }

    fun clearRecentItems() {
        _recentItems.value = emptyList()
        viewModelScope.launch(Dispatchers.IO) {
            prefs.clearRecentItems()
        }
    }

    fun loadLocalFileDirect(file: File) {
        inspectJob?.cancel()
        inspectJob = viewModelScope.launch {
            _isLoading.value = true
            _errorMessage.value = null

            withContext(Dispatchers.IO) {
                try {
                    currentPfd?.close()
                    currentSource?.close()

                    val fis = FileInputStream(file)
                    val channel = fis.channel
                    val source = FileChannelSource(channel, closeChannelOnClose = true)
                    currentSource = source

                    processSource(source, file.name, file.absolutePath)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: EncryptedFormatException) {
                    _screenState.value = ScreenState.Unsupported(
                        title = e.vendorFormat,
                        reason = e.message,
                        solution = e.solution,
                        technical = e.technicalDetails
                    )
                } catch (e: Exception) {
                    val rawMsg = e.message ?: "General Error"
                    val userFriendlyMsg = if (rawMsg.isBlank() || rawMsg.toIntOrNull() != null || rawMsg.startsWith("-")) {
                        "Failed to read firmware package ($rawMsg)."
                    } else {
                        rawMsg
                    }
                    _errorMessage.value = userFriendlyMsg
                } finally {
                    _isLoading.value = false
                }
            }
        }
    }

    fun startDownloadToUnpackr(url: String, context: Context) {
        val trimmed = url.trim()
        if (trimmed.isBlank() || (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true))) {
            android.widget.Toast.makeText(context, "Invalid URL. Please enter an http:// or https:// link", android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val probe = romDownloader.probeRemoteDownload(trimmed)
                val storageCheck = StorageHelper.checkAvailableSpace(context, probe.totalSize)
                if (!storageCheck.hasEnoughSpace) {
                    _storageWarning.value = StorageWarningState(
                        title = "Insufficient Storage Space",
                        message = "${probe.fileName} requires ${formatReadableBytes(probe.totalSize)}, while your device has ${formatReadableBytes(storageCheck.availableBytes)} free.",
                        requiredBytes = probe.totalSize,
                        availableBytes = storageCheck.availableBytes,
                        canProceedAnyway = storageCheck.availableBytes >= probe.totalSize,
                        onProceed = {
                            _storageWarning.value = null
                            romDownloader.startDownload(
                                originalUrl = trimmed,
                                resolvedUrl = probe.resolvedUrl,
                                fileName = probe.fileName,
                                totalBytes = probe.totalSize,
                                supportsResume = probe.supportsRange
                            )
                        }
                    )
                } else {
                    romDownloader.startDownload(
                        originalUrl = trimmed,
                        resolvedUrl = probe.resolvedUrl,
                        fileName = probe.fileName,
                        totalBytes = probe.totalSize,
                        supportsResume = probe.supportsRange
                    )
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        context,
                        "Failed to start download: ${e.message}",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /**
     * Checks storage, switches directly to the Downloads tab, and downloads the full original ROM
     * using the fastest server mirror with pause/resume/cancel progress tracking.
     */
    fun downloadFullRom(context: Context) {
        val httpSource = currentSource as? com.unpackr.engine.source.HttpFirmwareSource
        if (httpSource == null) {
            android.widget.Toast.makeText(context, "This file is not from a remote URL.", android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        val storageCheck = StorageHelper.checkAvailableSpace(context, httpSource.size)
        val launchAndSwitch: () -> Unit = {
            _storageWarning.value = null
            _screenState.value = ScreenState.Home
            _mainTab.value = 2
            romDownloader.startDownload(
                originalUrl = httpSource.url,
                resolvedUrl = httpSource.activeUrl,
                fileName = httpSource.fileName,
                totalBytes = httpSource.size,
                supportsResume = httpSource.supportsRange
            )
        }

        if (!storageCheck.hasEnoughSpace) {
            _storageWarning.value = StorageWarningState(
                title = "Insufficient Storage Space",
                message = "${httpSource.fileName} needs ${formatReadableBytes(httpSource.size)}, but only ${formatReadableBytes(storageCheck.availableBytes)} is available.",
                requiredBytes = httpSource.size,
                availableBytes = storageCheck.availableBytes,
                canProceedAnyway = storageCheck.availableBytes >= httpSource.size,
                onProceed = launchAndSwitch
            )
        } else {
            launchAndSwitch()
        }
    }

    fun startExtraction(bypassStorageCheck: Boolean = false) {
        val source = currentSource ?: return
        val handler = currentHandler ?: return
        val selection = _selectedPartitions.value.toList()
        if (selection.isEmpty()) return

        val context = getApplication<Application>()
        if (!bypassStorageCheck) {
            val detected = _screenState.value as? ScreenState.Detected
            val requiredBytes = detected?.info?.partitions
                ?.filter { it.name in selection }
                ?.sumOf { it.size } ?: 0L
            val storageCheck = StorageHelper.checkAvailableSpace(context, requiredBytes)
            if (!storageCheck.hasEnoughSpace) {
                _storageWarning.value = StorageWarningState(
                    title = "Insufficient Storage Space",
                    message = "Extracting ${selection.size} partition(s) requires ${formatReadableBytes(requiredBytes)}, while only ${formatReadableBytes(storageCheck.availableBytes)} is free.",
                    requiredBytes = requiredBytes,
                    availableBytes = storageCheck.availableBytes,
                    canProceedAnyway = storageCheck.availableBytes >= requiredBytes,
                    onProceed = {
                        _storageWarning.value = null
                        startExtraction(bypassStorageCheck = true)
                    }
                )
                return
            }
        }

        viewModelScope.launch {
            val stagingDir = File(context.cacheDir, "extract_staging_${System.currentTimeMillis()}").apply { mkdirs() }

            _screenState.value = ScreenState.Extracting(
                currentPartition = selection.first(),
                progress = 0f,
                speed = 0L,
                etaSeconds = 0L
            )

            ExtractionService.startService(context)
            ExtractionStateHolder.isExtracting.value = true
            ExtractionStateHolder.cancelRequested.value = false

            var lastPartitionName = selection.first()

            try {
                handler.extract(source, selection, stagingDir, _options.value).collect { event ->
                    when (event) {
                        is ExtractionEvent.PartitionStarted -> {
                            ExtractionStateHolder.currentEvent.value = event
                            lastPartitionName = event.partition
                            val prev = _screenState.value as? ScreenState.Extracting
                            _screenState.value = ScreenState.Extracting(
                                currentPartition = event.partition,
                                progress = prev?.progress ?: 0f,
                                speed = prev?.speed ?: 0L,
                                etaSeconds = prev?.etaSeconds ?: 0L
                            )
                        }
                        is ExtractionEvent.BytesWritten -> {
                            ExtractionStateHolder.currentEvent.value = event
                            val remainingBytes = (event.totalBytes - event.currentBytes).coerceAtLeast(0)
                            val eta = if (event.speedBytesPerSec > 0) remainingBytes / event.speedBytesPerSec else 0L
                            _screenState.value = ScreenState.Extracting(
                                currentPartition = event.partition,
                                progress = event.overallProgressFraction,
                                speed = event.speedBytesPerSec,
                                etaSeconds = eta
                            )
                        }
                        is ExtractionEvent.AllFinished -> {
                            val archiveFolder = PublicDownloadsHelper.buildArchiveFolderName(currentArchiveName)
                            val targetDisplayDir = "${PublicDownloadsHelper.PUBLIC_DISPLAY_DIR}/$archiveFolder"

                            _screenState.value = ScreenState.Extracting(
                                currentPartition = "Saving to $targetDisplayDir…",
                                progress = 0.99f,
                                speed = 0L,
                                etaSeconds = 0L
                            )

                            val exportedFiles = mutableListOf<ExtractedFile>()
                            val exportFailures = LinkedHashMap<String, String>(event.failed)

                            withContext(Dispatchers.IO) {
                                for (extracted in event.successful) {
                                    try {
                                        val exported = PublicDownloadsHelper.exportToPublicDownloads(
                                            context = context,
                                            stagedFile = extracted.file,
                                            archiveSubfolder = archiveFolder
                                        )
                                        exportedFiles.add(
                                            extracted.copy(
                                                file = exported.publicFile,
                                                sizeBytes = exported.sizeBytes,
                                                contentUri = exported.contentUri.toString(),
                                                displayPath = exported.displayPath
                                            )
                                        )
                                        extracted.file.delete()
                                    } catch (e: Exception) {
                                        exportFailures[extracted.partitionName] =
                                            e.message ?: "Failed to save to $targetDisplayDir"
                                    }
                                }
                            }

                            val finalEvent = ExtractionEvent.AllFinished(
                                successful = exportedFiles,
                                failed = exportFailures,
                                totalDurationMs = event.totalDurationMs
                            )
                            ExtractionStateHolder.currentEvent.value = finalEvent
                            ExtractionStateHolder.isExtracting.value = false
                            _screenState.value = ScreenState.Result(
                                successful = exportedFiles,
                                failed = exportFailures,
                                durationMs = event.totalDurationMs
                            )
                            refreshDownloadedFiles()
                        }
                        else -> {
                            ExtractionStateHolder.currentEvent.value = event
                        }
                    }
                }
            } catch (e: Exception) {
                ExtractionStateHolder.isExtracting.value = false
                _screenState.value = ScreenState.Result(
                    successful = emptyList(),
                    failed = mapOf(lastPartitionName to (e.message ?: "Extraction failed")),
                    durationMs = 0L
                )
            } finally {
                withContext(Dispatchers.IO) {
                    stagingDir.deleteRecursively()
                }
                ExtractionService.stopService(context)
            }
        }
    }

    fun cancelExtraction() {
        val context = getApplication<Application>()
        ExtractionStateHolder.cancelRequested.value = true
        ExtractionService.stopService(context)
        _screenState.value = ScreenState.Home
    }

    private fun getFileName(context: Context, uri: Uri): String? {
        var result: String? = null
        if (uri.scheme == "content") {
            val cursor = context.contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex != -1) {
                        result = it.getString(nameIndex)
                    }
                }
            }
        }
        if (result == null) {
            result = uri.path?.substringAfterLast('/')
        }
        return result
    }

    private fun formatReadableBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> "${"%.2f".format(gb)} GB"
            mb >= 1.0 -> "${"%.1f".format(mb)} MB"
            else -> "${"%.0f".format(kb)} KB"
        }
    }

    override fun onCleared() {
        super.onCleared()
        currentSource?.close()
        currentPfd?.close()
    }
}
