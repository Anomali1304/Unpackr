package com.unpackr.engine.source

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/**
 * Robust FirmwareSource implementation for remote HTTP/HTTPS links.
 * Optimized for high-latency CDNs (like Xiaomi/MIUI) by:
 * 1. Using a browser-like User-Agent.
 * 2. Caching the first and last 128KB of the file (critical for ZIP/TAR metadata).
 * 3. Minimizing small Range requests.
 */
class HttpFirmwareSource(
    val url: String,
    private val client: OkHttpClient = FastestServerResolver.sharedClient
) : FirmwareSource {

    companion object {
        private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"
        private const val HEAD_CACHE_SIZE = 512 * 1024 // 512KB cache for head (captures headers, payload manifest)
        private const val TAIL_CACHE_SIZE = 512 * 1024 // 512KB cache for tail (captures EOCD, zip64, central directory)

        fun defaultClient(): OkHttpClient = FastestServerResolver.sharedClient
    }

    override val size: Long
    val supportsRange: Boolean
    val fileName: String
    val activeUrl: String

    private var headCache: ByteArray? = null
    private var tailCache: ByteArray? = null
    private var tailOffset: Long = -1L

    private var rollingCache: ByteArray? = null
    private var rollingOffset: Long = -1L
    private val PREFETCH_SIZE = 1024 * 1024 // 1 MB prefetch buffer for smooth streaming

    init {
        val isGoogleDrive = GoogleDriveResolver.isGoogleDriveUrl(url)
        val candidates = FastestServerResolver.buildCandidateUrls(url)
        val probedResult = if (isGoogleDrive) {
            FastestServerResolver.probeFastestBlocking(url, client)
        } else if (candidates.size > 1) {
            try {
                FastestServerResolver.probeFastestBlocking(url, client)
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        activeUrl = probedResult?.resolvedUrl ?: url

        // Fetch head chunk (512KB) to inspect size and headers
        val headProbeReq = Request.Builder()
            .url(activeUrl)
            .header("User-Agent", USER_AGENT)
            .header("Range", "bytes=0-${HEAD_CACHE_SIZE - 1}")
            .get()
            .build()

        var remoteSize = -1L
        var isRangeSupported = false
        var detectedFileName = probedResult?.fileName ?: "remote_firmware.bin"
        var headBytes: ByteArray? = null

        client.newCall(headProbeReq).execute().use { response ->
            if (!response.isSuccessful && response.code != 206) {
                throw IOException("Remote server returned HTTP ${response.code} (URL might be expired or restricted)")
            }

            val contentType = response.header("Content-Type")?.lowercase().orEmpty()
            if (contentType.contains("text/html")) {
                throw IOException("Remote URL returned an HTML webpage instead of a binary firmware archive.")
            }

            val contentRange = response.header("Content-Range")
            val contentLength = response.header("Content-Length")
            val contentDisposition = response.header("Content-Disposition")

            remoteSize = if (contentRange != null && contentRange.contains("/")) {
                contentRange.substringAfterLast('/').toLongOrNull() ?: -1L
            } else {
                contentLength?.toLongOrNull() ?: -1L
            }

            if (remoteSize <= 0) {
                throw IOException("Unable to determine remote file size (Content-Length missing)")
            }

            isRangeSupported = response.code == 206
            detectedFileName = GoogleDriveResolver.parseContentDispositionFileName(contentDisposition)
                ?: probedResult?.fileName
                ?: url.substringBefore('?').substringAfterLast('/').ifBlank { "remote_firmware.bin" }

            if (isRangeSupported) {
                headBytes = response.body?.bytes()
            } else {
                throw IOException("Remote server does not support HTTP Range requests for partial inspection. Use the Downloads tab to download the full archive first.")
            }
        }

        size = remoteSize
        supportsRange = isRangeSupported
        fileName = detectedFileName
        headCache = headBytes

        // Immediately fetch TAIL cache (512KB) for ZIP EOCD / Central Directory
        val isZipHead = headBytes?.let { b ->
            b.size >= 4 && b[0] == 0x50.toByte() && b[1] == 0x4B.toByte()
        } ?: false

        if (supportsRange && size > TAIL_CACHE_SIZE && isZipHead) {
            tailOffset = (size - TAIL_CACHE_SIZE).coerceAtLeast(0L)
            val tailReq = Request.Builder()
                .url(activeUrl)
                .header("User-Agent", USER_AGENT)
                .header("Range", "bytes=$tailOffset-${size - 1}")
                .get()
                .build()

            try {
                client.newCall(tailReq).execute().use { resp ->
                    if (resp.isSuccessful || resp.code == 206) {
                        tailCache = resp.body?.bytes()
                    }
                }
            } catch (_: Exception) {}
        }
    }

    override fun read(position: Long, dst: ByteBuffer): Int {
        if (position >= size) return -1
        val lengthToRead = (size - position).coerceAtMost(dst.remaining().toLong()).toInt()
        if (lengthToRead <= 0) return 0

        // 1. Check head cache
        if (headCache != null && position < headCache!!.size) {
            val offsetInCache = position.toInt()
            val availableInCache = (headCache!!.size - offsetInCache).coerceAtMost(lengthToRead)
            if (availableInCache > 0) {
                dst.put(headCache!!, offsetInCache, availableInCache)
                return availableInCache
            }
        }

        // 2. Check tail cache (supports partial tail reads)
        if (tailCache != null && position >= tailOffset) {
            val offsetInCache = (position - tailOffset).toInt()
            if (offsetInCache < tailCache!!.size) {
                val availableInCache = (tailCache!!.size - offsetInCache).coerceAtMost(lengthToRead)
                if (availableInCache > 0) {
                    dst.put(tailCache!!, offsetInCache, availableInCache)
                    return availableInCache
                }
            }
        }

        // 3. Check rolling cache (supports partial rolling hits)
        if (rollingCache != null && position >= rollingOffset) {
            val offsetInCache = (position - rollingOffset).toInt()
            if (offsetInCache < rollingCache!!.size) {
                val availableInCache = (rollingCache!!.size - offsetInCache).coerceAtMost(lengthToRead)
                if (availableInCache > 0) {
                    dst.put(rollingCache!!, offsetInCache, availableInCache)
                    return availableInCache
                }
            }
        }

        // 4. Network request with smart prefetch
        val fetchSize = maxOf(lengthToRead, PREFETCH_SIZE).toLong().coerceAtMost(size - position).toInt()
        val endPosition = position + fetchSize - 1

        val req = Request.Builder()
            .url(activeUrl)
            .header("User-Agent", USER_AGENT)
            .header("Range", "bytes=$position-$endPosition")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 206) {
                throw IOException("Range request failed: HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IOException("Empty response body")
            val bytes = body.bytes()
            
            rollingCache = bytes
            rollingOffset = position

            val toDeliver = lengthToRead.coerceAtMost(bytes.size)
            dst.put(bytes, 0, toDeliver)
            return toDeliver
        }
    }

    override fun close() {}
}
