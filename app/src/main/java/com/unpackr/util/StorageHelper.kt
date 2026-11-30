package com.unpackr.util

import android.content.Context
import android.os.Environment
import android.os.StatFs
import java.io.File

data class StorageCheckResult(
    val availableBytes: Long,
    val requiredBytes: Long,
    val hasEnoughSpace: Boolean,
    val deficitBytes: Long
)

object StorageHelper {

    private const val DEFAULT_SAFETY_MARGIN_BYTES = 32L * 1024L * 1024L // 32 MB safety margin

    fun getAvailableStorageBytes(context: Context): Long {
        val candidates = listOfNotNull(
            try {
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            } catch (_: Exception) {
                null
            },
            context.filesDir,
            Environment.getDataDirectory()
        )
        for (dir in candidates) {
            try {
                val target: File = if (dir.exists()) dir else dir.parentFile ?: continue
                if (target.exists()) {
                    return StatFs(target.absolutePath).availableBytes
                }
            } catch (_: Exception) {
            }
        }
        return Long.MAX_VALUE
    }

    fun checkAvailableSpace(
        context: Context,
        requiredBytes: Long,
        safetyMarginBytes: Long = DEFAULT_SAFETY_MARGIN_BYTES
    ): StorageCheckResult {
        val available = getAvailableStorageBytes(context)
        if (requiredBytes <= 0L) {
            return StorageCheckResult(
                availableBytes = available,
                requiredBytes = 0L,
                hasEnoughSpace = true,
                deficitBytes = 0L
            )
        }
        val neededWithMargin = requiredBytes + safetyMarginBytes
        val enough = available >= neededWithMargin
        val deficit = (neededWithMargin - available).coerceAtLeast(0L)
        return StorageCheckResult(
            availableBytes = available,
            requiredBytes = requiredBytes,
            hasEnoughSpace = enough,
            deficitBytes = deficit
        )
    }
}
