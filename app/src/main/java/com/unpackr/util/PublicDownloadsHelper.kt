package com.unpackr.util

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.unpackr.ui.viewmodel.DownloadedFileItem
import java.io.File
import java.io.FileInputStream
import java.io.IOException

data class ExportedDownloadResult(
    val publicFile: File,
    val contentUri: Uri,
    val displayPath: String,
    val actualFileName: String,
    val sizeBytes: Long
)

object PublicDownloadsHelper {

    const val PUBLIC_DISPLAY_DIR = "/sdcard/Download/Unpackr"
    private val BASE_RELATIVE_PATH = "${Environment.DIRECTORY_DOWNLOADS}/Unpackr"

    private val KNOWN_COMPOUND_EXTENSIONS = listOf(
        ".tar.md5", ".tar.gz", ".tar.xz", ".tar.bz2", ".tar.zst", ".new.dat.br"
    )
    private val KNOWN_SINGLE_EXTENSIONS = setOf(
        "zip", "tgz", "tar", "bin", "img", "raw", "lz4", "xz", "gz", "ozip", "ofp", "pac", "nb0"
    )

    /**
     * Converts an archive filename (e.g. `miui_ROCKIDGlobal_OS1.0.7.0.zip` or `rom.tar.md5`)
     * into a safe, clean directory name for grouping extracted partitions under `/sdcard/Download/Unpackr/<folder>/`.
     */
    fun buildArchiveFolderName(archiveFileName: String): String {
        val base = archiveFileName
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()

        if (base.isBlank()) return "extracted"

        val lower = base.lowercase()
        var stripped = base
        val compoundMatch = KNOWN_COMPOUND_EXTENSIONS.firstOrNull { lower.endsWith(it) }
        if (compoundMatch != null) {
            stripped = base.dropLast(compoundMatch.length)
        } else {
            val dotIdx = base.lastIndexOf('.')
            if (dotIdx > 0) {
                val ext = lower.substring(dotIdx + 1)
                if (ext in KNOWN_SINGLE_EXTENSIONS) {
                    stripped = base.substring(0, dotIdx)
                }
            }
        }

        val sanitized = stripped
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .trim(' ', '.')
            .take(120)

        return sanitized.ifBlank { "extracted" }
    }

    fun getPublicUnpackrDir(): File {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "Unpackr"
        )
        try {
            if (!dir.exists()) {
                dir.mkdirs()
            }
        } catch (_: Exception) {
            // Scoped Storage on API 29+ creates the directory lazily via MediaStore/DownloadManager
        }
        return dir
    }

    /**
     * Exports a finished staging file into `/sdcard/Download/Unpackr/` (or `/sdcard/Download/Unpackr/<archiveSubfolder>/`)
     * via [MediaStore.Downloads] (requires zero storage permissions on Android 10+).
     */
    fun exportToPublicDownloads(
        context: Context,
        stagedFile: File,
        archiveSubfolder: String? = null,
        targetFileName: String = stagedFile.name
    ): ExportedDownloadResult {
        if (!stagedFile.exists()) {
            throw IOException("Staging file does not exist: ${stagedFile.absolutePath}")
        }

        val cleanSubfolder = archiveSubfolder?.trim()?.takeIf { it.isNotBlank() }
        val relPathNoSlash = if (cleanSubfolder != null) {
            "$BASE_RELATIVE_PATH/$cleanSubfolder"
        } else {
            BASE_RELATIVE_PATH
        }
        val relPathWithSlash = "$relPathNoSlash/"
        val displayDir = if (cleanSubfolder != null) {
            "$PUBLIC_DISPLAY_DIR/$cleanSubfolder"
        } else {
            PUBLIC_DISPLAY_DIR
        }

        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI

        // Remove any previous copy owned by Unpackr with the same filename in the same folder
        try {
            resolver.delete(
                collection,
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND (${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?)",
                arrayOf(targetFileName, relPathWithSlash, relPathNoSlash)
            )
        } catch (_: SecurityException) {
            // File may belong to another app; MediaStore will auto-suffix safely
        } catch (_: Exception) {
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, targetFileName)
            put(MediaStore.MediaColumns.MIME_TYPE, guessMimeType(targetFileName))
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPathNoSlash)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val insertedUri = resolver.insert(collection, values)
            ?: throw IOException("Failed to create MediaStore entry in $displayDir for $targetFileName")

        try {
            resolver.openOutputStream(insertedUri, "w")?.use { outStream ->
                FileInputStream(stagedFile).use { inStream ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val read = inStream.read(buffer)
                        if (read == -1) break
                        outStream.write(buffer, 0, read)
                    }
                    outStream.flush()
                }
            } ?: throw IOException("Failed to open output stream for $insertedUri")

            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(insertedUri, publishValues, null, null)
        } catch (e: Exception) {
            try {
                resolver.delete(insertedUri, null, null)
            } catch (_: Exception) {
            }
            throw IOException("Failed to write $targetFileName to $displayDir: ${e.message}", e)
        }

        var actualName = targetFileName
        val defaultParentDir = if (cleanSubfolder != null) {
            File(getPublicUnpackrDir(), cleanSubfolder)
        } else {
            getPublicUnpackrDir()
        }
        var resolvedFile = File(defaultParentDir, targetFileName)
        var actualSize = stagedFile.length()

        try {
            resolver.query(
                insertedUri,
                arrayOf(
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.DATA
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)

                    if (nameIdx != -1) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { actualName = it }
                    }
                    if (sizeIdx != -1) {
                        val queriedSize = cursor.getLong(sizeIdx)
                        if (queriedSize > 0L) actualSize = queriedSize
                    }
                    val dataPath = if (dataIdx != -1) cursor.getString(dataIdx) else null
                    resolvedFile = if (!dataPath.isNullOrBlank()) {
                        File(dataPath)
                    } else {
                        File(defaultParentDir, actualName)
                    }
                }
            }
        } catch (_: Exception) {
            resolvedFile = File(defaultParentDir, actualName)
        }

        return ExportedDownloadResult(
            publicFile = resolvedFile,
            contentUri = insertedUri,
            displayPath = "$displayDir/$actualName",
            actualFileName = actualName,
            sizeBytes = actualSize
        )
    }

    /**
     * Streams ordered multi-segment staging files directly into `/sdcard/Download/Unpackr/<targetFileName>`
     * via [MediaStore.Downloads], deleting each segment right after streaming to minimize peak storage use.
     */
    fun exportSegmentsToPublicDownloads(
        context: Context,
        segmentFiles: List<File>,
        targetFileName: String
    ): ExportedDownloadResult {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val relPathWithSlash = "$BASE_RELATIVE_PATH/"

        try {
            resolver.delete(
                collection,
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND (${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?)",
                arrayOf(targetFileName, relPathWithSlash, BASE_RELATIVE_PATH)
            )
        } catch (_: Exception) {
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, targetFileName)
            put(MediaStore.MediaColumns.MIME_TYPE, guessMimeType(targetFileName))
            put(MediaStore.MediaColumns.RELATIVE_PATH, BASE_RELATIVE_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val insertedUri = resolver.insert(collection, values)
            ?: throw IOException("Failed to create MediaStore entry in $PUBLIC_DISPLAY_DIR for $targetFileName")

        var totalWritten = 0L
        try {
            resolver.openOutputStream(insertedUri, "w")?.use { outStream ->
                val buffer = ByteArray(256 * 1024)
                for (seg in segmentFiles) {
                    if (!seg.exists()) continue
                    FileInputStream(seg).use { inStream ->
                        while (true) {
                            val read = inStream.read(buffer)
                            if (read == -1) break
                            outStream.write(buffer, 0, read)
                            totalWritten += read
                        }
                    }
                    seg.delete()
                }
                outStream.flush()
            } ?: throw IOException("Failed to open output stream for $insertedUri")

            resolver.update(
                insertedUri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null
            )
        } catch (e: Exception) {
            try {
                resolver.delete(insertedUri, null, null)
            } catch (_: Exception) {
            }
            throw IOException("Failed to save $targetFileName to $PUBLIC_DISPLAY_DIR: ${e.message}", e)
        }

        return ExportedDownloadResult(
            publicFile = File(getPublicUnpackrDir(), targetFileName),
            contentUri = insertedUri,
            displayPath = "$PUBLIC_DISPLAY_DIR/$targetFileName",
            actualFileName = targetFileName,
            sizeBytes = totalWritten
        )
    }

    /**
     * Lists files stored in `/sdcard/Download/Unpackr/` and its archive subfolders
     * by combining [MediaStore.Downloads] queries with direct directory scanning.
     */
    fun listPublicDownloads(context: Context): List<DownloadedFileItem> {
        val itemsByKey = LinkedHashMap<String, DownloadedFileItem>()
        val publicDir = getPublicUnpackrDir()

        try {
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.DATA
            )
            val selection =
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
            val selectionArgs = arrayOf("%$BASE_RELATIVE_PATH%")
            val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"

            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val dateCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val relCol = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)

                while (cursor.moveToNext()) {
                    val id = if (idCol != -1) cursor.getLong(idCol) else continue
                    val name = if (nameCol != -1) cursor.getString(nameCol) else null
                    if (name.isNullOrBlank() || name.startsWith(".")) continue

                    val relPath = (if (relCol != -1) cursor.getString(relCol) else null)
                        ?.trimEnd('/') ?: BASE_RELATIVE_PATH
                    val subFolder = relPath.substringAfter(BASE_RELATIVE_PATH, "").trim('/')
                    val displayLocation = if (subFolder.isNotEmpty()) {
                        "$PUBLIC_DISPLAY_DIR/$subFolder"
                    } else {
                        PUBLIC_DISPLAY_DIR
                    }

                    val size = if (sizeCol != -1) cursor.getLong(sizeCol) else 0L
                    val modifiedSec = if (dateCol != -1) cursor.getLong(dateCol) else 0L
                    val dataPath = if (dataCol != -1) cursor.getString(dataCol) else null
                    val defaultParent = if (subFolder.isNotEmpty()) File(publicDir, subFolder) else publicDir
                    val file = if (!dataPath.isNullOrBlank()) File(dataPath) else File(defaultParent, name)
                    val contentUri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)

                    val resolvedSize = if (size > 0L) size else file.length()
                    val resolvedModified = if (modifiedSec > 0L) modifiedSec * 1000L else file.lastModified()
                    val dedupeKey = "$subFolder/$name".lowercase()

                    itemsByKey.putIfAbsent(
                        dedupeKey,
                        DownloadedFileItem(
                            name = name,
                            file = file,
                            sizeBytes = resolvedSize,
                            lastModified = resolvedModified,
                            contentUri = contentUri,
                            displayLocation = displayLocation
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }

        // Direct directory scan (root Download/Unpackr and 1-level archive subfolders)
        try {
            publicDir.listFiles()?.forEach { entry ->
                if (entry.name.startsWith(".") || entry.name.startsWith(".pending", ignoreCase = true)) {
                    return@forEach
                }
                if (entry.isFile) {
                    val key = "/${entry.name}".lowercase()
                    itemsByKey.putIfAbsent(
                        key,
                        DownloadedFileItem(
                            name = entry.name,
                            file = entry,
                            sizeBytes = entry.length(),
                            lastModified = entry.lastModified(),
                            contentUri = null,
                            displayLocation = PUBLIC_DISPLAY_DIR
                        )
                    )
                } else if (entry.isDirectory) {
                    val subFolder = entry.name
                    entry.listFiles()
                        ?.filter { it.isFile && !it.name.startsWith(".") && !it.name.startsWith(".pending", ignoreCase = true) }
                        ?.forEach { nested ->
                            val key = "$subFolder/${nested.name}".lowercase()
                            itemsByKey.putIfAbsent(
                                key,
                                DownloadedFileItem(
                                    name = nested.name,
                                    file = nested,
                                    sizeBytes = nested.length(),
                                    lastModified = nested.lastModified(),
                                    contentUri = null,
                                    displayLocation = "$PUBLIC_DISPLAY_DIR/$subFolder"
                                )
                            )
                        }
                }
            }
        } catch (_: Exception) {
        }

        return itemsByKey.values.sortedByDescending { it.lastModified }
    }

    fun deletePublicDownload(context: Context, item: DownloadedFileItem): Boolean {
        var deleted = false
        if (item.contentUri != null) {
            try {
                deleted = context.contentResolver.delete(item.contentUri, null, null) > 0
            } catch (_: Exception) {
            }
        }
        if (item.file.exists()) {
            try {
                if (item.file.delete()) {
                    deleted = true
                }
            } catch (_: Exception) {
            }
        }
        return deleted || !item.file.exists()
    }

    fun findPublicDownloadUriByName(context: Context, fileName: String): Uri? {
        try {
            val projection = arrayOf(MediaStore.MediaColumns._ID)
            val selection =
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                arrayOf(fileName, "%$BASE_RELATIVE_PATH%"),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    return ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun guessMimeType(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase()) {
            "zip" -> "application/zip"
            "gz", "tgz" -> "application/gzip"
            "tar" -> "application/x-tar"
            else -> "application/octet-stream"
        }
    }
}
