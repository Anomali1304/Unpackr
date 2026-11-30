package com.unpackr.engine.source

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Resolves public Google Drive share/download links into direct binary URLs capable of
 * HTTP Range inspection and multi-stream downloads, bypassing the >100MB virus-scan HTML gate.
 */
object GoogleDriveResolver {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"
    private const val MAX_HTML_PEEK_BYTES = 256L * 1024L

    private val DRIVE_HOSTS = setOf(
        "drive.google.com",
        "docs.google.com",
        "drive.usercontent.google.com"
    )

    private val FILE_D_REGEX = Regex("""/file/d/([A-Za-z0-9_-]+)""")
    private val ID_QUERY_REGEX = Regex("""[?&]id=([A-Za-z0-9_-]+)""")
    private val FOLDER_REGEX = Regex("""/drive/(?:u/\d+/)?folders/""")
    private val FORM_ACTION_REGEX = Regex(
        """<form[^>]*\baction=["']([^"']+)["'][^>]*>""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val INPUT_TAG_REGEX = Regex(
        """<input\b[^>]*>""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val ATTR_NAME_REGEX = Regex("""\bname=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val ATTR_VALUE_REGEX = Regex("""\bvalue=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
    private val ATTR_TYPE_REGEX = Regex("""\btype=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    fun isGoogleDriveUrl(url: String): Boolean {
        return try {
            val host = URI(url.trim()).host?.lowercase() ?: return false
            host in DRIVE_HOSTS
        } catch (_: Exception) {
            false
        }
    }

    fun extractFileId(url: String): String {
        val trimmed = url.trim()
        if (FOLDER_REGEX.containsMatchIn(trimmed)) {
            throw IOException("Google Drive folder links are not supported. Please paste a direct file share link.")
        }
        if (trimmed.contains("docs.google.com/document/") ||
            trimmed.contains("docs.google.com/spreadsheets/") ||
            trimmed.contains("docs.google.com/presentation/")
        ) {
            throw IOException("Google Docs/Sheets/Slides links are not firmware archives.")
        }

        FILE_D_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
        ID_QUERY_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }

        throw IOException("Could not extract Google Drive file ID from this URL.")
    }

    fun buildDirectDownloadUrl(fileId: String): String {
        return "https://drive.usercontent.google.com/download?id=$fileId&export=download&confirm=t"
    }

    fun parseContentDispositionFileName(header: String?): String? {
        if (header.isNullOrBlank()) return null

        // 1. Prefer RFC 5987 filename*=UTF-8''...
        val extMatch = Regex("""filename\*\s*=\s*UTF-8''([^;\r\n]+)""", RegexOption.IGNORE_CASE)
            .find(header)
        if (extMatch != null) {
            val encoded = extMatch.groupValues[1].trim().trim('"', '\'')
            val decoded = try {
                URLDecoder.decode(encoded, StandardCharsets.UTF_8.name())
            } catch (_: Exception) {
                encoded
            }
            if (decoded.isNotBlank()) return decoded
        }

        // 2. Fallback to standard filename="..." or filename=...
        val quotedMatch = Regex("""filename\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
            .find(header)
        if (quotedMatch != null) {
            val name = quotedMatch.groupValues[1].trim()
            if (name.isNotBlank()) return name
        }

        val plainMatch = Regex("""filename\s*=\s*([^;\r\n]+)""", RegexOption.IGNORE_CASE)
            .find(header)
        if (plainMatch != null) {
            val name = plainMatch.groupValues[1].trim().trim('"', '\'', ' ')
            if (name.isNotBlank()) return name
        }

        return null
    }

    fun extractConfirmationFormUrl(html: String, baseUrl: String): String? {
        val actionMatch = FORM_ACTION_REGEX.find(html) ?: return null
        val rawAction = actionMatch.groupValues[1].replace("&amp;", "&").trim()
        val resolvedAction = baseUrl.toHttpUrlOrNull()?.resolve(rawAction)
            ?: rawAction.toHttpUrlOrNull()
            ?: return null

        val builder = resolvedAction.newBuilder()
        val params = linkedMapOf<String, String>()

        for (tagMatch in INPUT_TAG_REGEX.findAll(html)) {
            val tag = tagMatch.value
            val type = ATTR_TYPE_REGEX.find(tag)?.groupValues?.getOrNull(1)?.lowercase()
            if (type != null && type != "hidden") continue
            val name = ATTR_NAME_REGEX.find(tag)?.groupValues?.getOrNull(1) ?: continue
            val value = ATTR_VALUE_REGEX.find(tag)?.groupValues?.getOrNull(1)?.replace("&amp;", "&") ?: ""
            params[name] = value
        }

        if (params.isEmpty()) return null
        if (!params.containsKey("confirm")) {
            params["confirm"] = "t"
        }

        // Clear existing query params from action URL so we don't duplicate keys
        resolvedAction.queryParameterNames.forEach { builder.removeAllQueryParameters(it) }
        params.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        return builder.build().toString()
    }

    fun detectHtmlError(html: String, finalUrl: String): String? {
        val lowerHtml = html.lowercase()
        val lowerUrl = finalUrl.lowercase()

        if (lowerUrl.contains("accounts.google.com") ||
            lowerHtml.contains("servicelogin") ||
            lowerHtml.contains("you need access") ||
            lowerHtml.contains("request access")
        ) {
            return "Google Drive file is private or restricted. Set sharing permission to 'Anyone with the link'."
        }

        if (lowerHtml.contains("too many users have viewed or downloaded") ||
            lowerHtml.contains("download quota exceeded") ||
            lowerHtml.contains("quota exceeded for this file")
        ) {
            return "Google Drive download quota exceeded for this file. Try again later or make a copy in your own Drive."
        }

        return null
    }

    fun resolveAndProbe(
        originalUrl: String,
        client: OkHttpClient
    ): RemoteProbeResult {
        val fileId = extractFileId(originalUrl)
        val candidates = buildList {
            val trimmed = originalUrl.trim()
            if (trimmed.contains("drive.usercontent.google.com/download", ignoreCase = true) &&
                trimmed.contains("uuid=", ignoreCase = true)
            ) {
                add(trimmed)
            }
            add(buildDirectDownloadUrl(fileId))
            add("https://drive.google.com/uc?export=download&confirm=t&id=$fileId")
        }.distinct()

        var lastError: IOException? = null

        for (candidate in candidates) {
            try {
                val result = probeCandidate(originalUrl, candidate, client, allowFormFollow = true)
                if (result != null) return result
            } catch (e: IOException) {
                lastError = e
                // Fail fast on deterministic access/quota errors
                if (e.message?.contains("private", ignoreCase = true) == true ||
                    e.message?.contains("quota", ignoreCase = true) == true
                ) {
                    throw e
                }
            }
        }

        throw lastError ?: IOException("Unable to resolve Google Drive direct download link. Ensure the file is shared as 'Anyone with the link'.")
    }

    private fun probeCandidate(
        originalUrl: String,
        candidateUrl: String,
        client: OkHttpClient,
        allowFormFollow: Boolean
    ): RemoteProbeResult? {
        val startMs = System.currentTimeMillis()
        val req = Request.Builder()
            .url(candidateUrl)
            .header("User-Agent", USER_AGENT)
            .header("Range", "bytes=0-0")
            .get()
            .build()

        client.newCall(req).execute().use { response ->
            val finalUrl = response.request.url.toString()
            if (finalUrl.contains("accounts.google.com", ignoreCase = true)) {
                throw IOException("Google Drive file is private or restricted. Set sharing permission to 'Anyone with the link'.")
            }

            if (!response.isSuccessful && response.code != 206) {
                if (response.code == 403 || response.code == 401) {
                    throw IOException("Google Drive denied access (HTTP ${response.code}). Ensure the link is public ('Anyone with the link').")
                }
                if (response.code == 404) {
                    throw IOException("Google Drive file not found (HTTP 404). Check that the link is valid.")
                }
                return null
            }

            val contentType = response.header("Content-Type")?.lowercase().orEmpty()
            if (contentType.contains("text/html")) {
                val body = response.body ?: return null
                val source = body.source()
                source.request(MAX_HTML_PEEK_BYTES)
                val peekSize = source.buffer.size.coerceAtMost(MAX_HTML_PEEK_BYTES)
                val html = source.buffer.clone().readString(peekSize, StandardCharsets.UTF_8)

                detectHtmlError(html, finalUrl)?.let { throw IOException(it) }

                if (allowFormFollow) {
                    val confirmedUrl = extractConfirmationFormUrl(html, finalUrl)
                    if (confirmedUrl != null) {
                        return probeCandidate(
                            originalUrl = originalUrl,
                            candidateUrl = confirmedUrl,
                            client = client,
                            allowFormFollow = false
                        )
                    }
                }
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

            val fileName = parseContentDispositionFileName(contentDisposition)
                ?: "gdrive_${extractFileId(originalUrl)}.zip"

            return RemoteProbeResult(
                originalUrl = originalUrl,
                resolvedUrl = finalUrl,
                totalSize = totalSize,
                supportsRange = response.code == 206,
                fileName = fileName,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        }
    }
}
