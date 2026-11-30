package com.unpackr.engine.source

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class RemoteProbeResult(
    val originalUrl: String,
    val resolvedUrl: String,
    val totalSize: Long,
    val supportsRange: Boolean,
    val fileName: String,
    val latencyMs: Long
)

/**
 * Automatically selects the fastest server IP/CDN mirror for both archive inspection and full ROM downloads.
 */
object FastestServerResolver {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"
    private const val CACHE_TTL_MS = 5 * 60 * 1000L

    private val XIAOMI_MIRROR_HOSTS = listOf(
        "cdnorg.d.miui.com",
        "bigota.d.miui.com",
        "hugeota.d.miui.com"
    )

    private data class CachedDnsEntry(val addresses: List<InetAddress>, val timestampMs: Long)
    private data class CachedUrlEntry(val result: RemoteProbeResult, val timestampMs: Long)

    private val dnsCache = ConcurrentHashMap<String, CachedDnsEntry>()
    private val urlCache = ConcurrentHashMap<String, CachedUrlEntry>()

    /**
     * Custom OkHttp Dns that orders resolved IPs by lowest TCP handshake latency.
     */
    val fastestDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val now = System.currentTimeMillis()
            dnsCache[hostname]?.takeIf { now - it.timestampMs < CACHE_TTL_MS }?.let {
                return it.addresses
            }

            val raw = Dns.SYSTEM.lookup(hostname)
            if (raw.size <= 1) {
                dnsCache[hostname] = CachedDnsEntry(raw, now)
                return raw
            }

            val ranked = rankAddressesByTcpRtt(raw)
            dnsCache[hostname] = CachedDnsEntry(ranked, now)
            return ranked
        }
    }

    private val cookieStore = ConcurrentHashMap<String, List<Cookie>>()

    private val inMemoryCookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val key = url.host.lowercase()
            val merged = (cookieStore[key].orEmpty() + cookies)
                .associateBy { "${it.name}@${it.path}" }
                .values
                .filter { it.expiresAt > System.currentTimeMillis() }
            cookieStore[key] = merged
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            val host = url.host.lowercase()
            return cookieStore.entries
                .filter { (cookieHost, _) -> host == cookieHost || host.endsWith(".$cookieHost") }
                .flatMap { it.value }
                .filter { it.expiresAt > now && it.matches(url) }
        }
    }

    val sharedClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 16
        }
        OkHttpClient.Builder()
            .dns(fastestDns)
            .cookieJar(inMemoryCookieJar)
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(8, 2, TimeUnit.MINUTES))
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private fun rankAddressesByTcpRtt(addresses: List<InetAddress>): List<InetAddress> {
        val latencies = ConcurrentHashMap<InetAddress, Long>()
        val threads = addresses.take(6).map { addr ->
            Thread {
                val start = System.nanoTime()
                var socket: Socket? = null
                try {
                    socket = Socket()
                    socket.connect(InetSocketAddress(addr, 443), 1200)
                    latencies[addr] = System.nanoTime() - start
                } catch (_: Exception) {
                    latencies[addr] = Long.MAX_VALUE
                } finally {
                    try {
                        socket?.close()
                    } catch (_: Exception) {
                    }
                }
            }.apply { start() }
        }
        threads.forEach {
            try {
                it.join(1300)
            } catch (_: Exception) {
            }
        }
        return addresses.sortedBy { latencies[it] ?: Long.MAX_VALUE }
    }

    fun buildCandidateUrls(originalUrl: String): List<String> {
        return try {
            val uri = URI(originalUrl)
            val host = uri.host?.lowercase() ?: return listOf(originalUrl)
            if (host in XIAOMI_MIRROR_HOSTS) {
                val list = mutableListOf(originalUrl)
                for (mirror in XIAOMI_MIRROR_HOSTS) {
                    if (mirror != host) {
                        val candidate = URI(
                            uri.scheme,
                            uri.userInfo,
                            mirror,
                            uri.port,
                            uri.path,
                            uri.query,
                            uri.fragment
                        ).toString()
                        list.add(candidate)
                    }
                }
                list
            } else {
                listOf(originalUrl)
            }
        } catch (_: Exception) {
            listOf(originalUrl)
        }
    }

    /**
     * Probes the original URL (and verified mirrors if applicable) concurrently and selects
     * the fastest server returning the exact same resource size.
     */
    suspend fun probeAndSelectFastest(
        originalUrl: String,
        client: OkHttpClient = sharedClient
    ): RemoteProbeResult = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        urlCache[originalUrl]?.takeIf { now - it.timestampMs < CACHE_TTL_MS }?.let {
            return@withContext it.result
        }

        if (GoogleDriveResolver.isGoogleDriveUrl(originalUrl)) {
            val gdriveResult = GoogleDriveResolver.resolveAndProbe(originalUrl, client)
            urlCache[originalUrl] = CachedUrlEntry(gdriveResult, now)
            return@withContext gdriveResult
        }

        val candidates = buildCandidateUrls(originalUrl)
        if (candidates.size == 1) {
            val single = probeSingleUrl(originalUrl, originalUrl, client)
                ?: throw IOException("Failed to connect to remote server.")
            urlCache[originalUrl] = CachedUrlEntry(single, now)
            return@withContext single
        }

        val probes = coroutineScope {
            candidates.map { candidate ->
                async(Dispatchers.IO) {
                    probeSingleUrl(originalUrl, candidate, client)
                }
            }.awaitAll().filterNotNull()
        }

        if (probes.isEmpty()) {
            throw IOException("Unable to reach remote server or mirrors.")
        }

        val originalProbe = probes.firstOrNull { it.resolvedUrl == originalUrl }
        val validProbes = if (originalProbe != null) {
            probes.filter { it.totalSize == originalProbe.totalSize }
        } else {
            probes
        }

        val fastest = validProbes.minByOrNull { it.latencyMs } ?: probes.first()
        urlCache[originalUrl] = CachedUrlEntry(fastest, now)
        fastest
    }

    /**
     * Blocking convenience wrapper for synchronous callers like [HttpFirmwareSource] initialization.
     */
    fun probeFastestBlocking(
        originalUrl: String,
        client: OkHttpClient = sharedClient
    ): RemoteProbeResult {
        val now = System.currentTimeMillis()
        urlCache[originalUrl]?.takeIf { now - it.timestampMs < CACHE_TTL_MS }?.let {
            return it.result
        }

        if (GoogleDriveResolver.isGoogleDriveUrl(originalUrl)) {
            val gdriveResult = GoogleDriveResolver.resolveAndProbe(originalUrl, client)
            urlCache[originalUrl] = CachedUrlEntry(gdriveResult, now)
            return gdriveResult
        }

        val candidates = buildCandidateUrls(originalUrl)
        if (candidates.size == 1) {
            val single = probeSingleUrl(originalUrl, originalUrl, client)
                ?: throw IOException("Failed to connect to remote server.")
            urlCache[originalUrl] = CachedUrlEntry(single, now)
            return single
        }

        val results = ConcurrentHashMap<String, RemoteProbeResult>()
        val threads = candidates.map { candidate ->
            Thread {
                probeSingleUrl(originalUrl, candidate, client)?.let {
                    results[candidate] = it
                }
            }.apply { start() }
        }
        threads.forEach {
            try {
                it.join(8000)
            } catch (_: Exception) {
            }
        }

        if (results.isEmpty()) {
            throw IOException("Unable to reach remote server or mirrors.")
        }

        val originalProbe = results[originalUrl]
        val valid = if (originalProbe != null) {
            results.values.filter { it.totalSize == originalProbe.totalSize }
        } else {
            results.values.toList()
        }
        val fastest = valid.minByOrNull { it.latencyMs } ?: results.values.first()
        urlCache[originalUrl] = CachedUrlEntry(fastest, now)
        return fastest
    }

    private fun probeSingleUrl(
        originalUrl: String,
        candidateUrl: String,
        client: OkHttpClient
    ): RemoteProbeResult? {
        val startMs = System.currentTimeMillis()
        val req = Request.Builder()
            .url(candidateUrl)
            .header("User-Agent", USER_AGENT)
            .header("Range", "bytes=0-0")
            .get()
            .build()

        return try {
            client.newCall(req).execute().use { response ->
                if (!response.isSuccessful && response.code != 206) {
                    return null
                }
                val contentRange = response.header("Content-Range")
                val contentLength = response.header("Content-Length")
                val contentDisposition = response.header("Content-Disposition")

                val totalSize = if (contentRange != null && contentRange.contains("/")) {
                    contentRange.substringAfterLast('/').toLongOrNull() ?: -1L
                } else {
                    contentLength?.toLongOrNull() ?: -1L
                }

                if (totalSize <= 0L) return null

                val supportsRange = response.code == 206
                val fileName = GoogleDriveResolver.parseContentDispositionFileName(contentDisposition)
                    ?: originalUrl.substringBefore('?').substringAfterLast('/').ifBlank { "remote_firmware.bin" }

                RemoteProbeResult(
                    originalUrl = originalUrl,
                    resolvedUrl = candidateUrl,
                    totalSize = totalSize,
                    supportsRange = supportsRange,
                    fileName = fileName,
                    latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}
