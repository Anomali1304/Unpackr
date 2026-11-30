package com.unpackr.util

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.unpackr.engine.model.ExtractionOptions
import com.unpackr.ui.viewmodel.RecentFirmwareItem
import kotlinx.coroutines.flow.first

private val Context.unpackrDataStore: DataStore<Preferences> by preferencesDataStore(name = "unpackr_prefs")

object RecentItemsSerializer {

    fun serialize(items: List<RecentFirmwareItem>): String {
        val sb = StringBuilder()
        sb.append('[')
        items.forEachIndexed { index, item ->
            if (index > 0) sb.append(',')
            sb.append('{')
            sb.append("\"name\":").append(encodeJsonString(item.name)).append(',')
            sb.append("\"uriString\":").append(encodeJsonString(item.uriString)).append(',')
            sb.append("\"sizeBytes\":").append(item.sizeBytes).append(',')
            sb.append("\"detectedFormat\":").append(encodeJsonString(item.detectedFormat))
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    fun deserialize(rawJson: String?): List<RecentFirmwareItem> {
        if (rawJson.isNullOrBlank()) return emptyList()
        return try {
            val trimmed = rawJson.trim()
            if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return emptyList()
            val parser = SimpleJsonParser(trimmed)
            parser.parseRecentList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun encodeJsonString(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private class SimpleJsonParser(private val src: String) {
        private var pos = 0

        fun parseRecentList(): List<RecentFirmwareItem> {
            skipWhitespace()
            expect('[')
            skipWhitespace()
            val result = mutableListOf<RecentFirmwareItem>()
            if (peek() == ']') {
                pos++
                return result
            }
            while (pos < src.length) {
                skipWhitespace()
                val obj = parseObject()
                val name = obj["name"] as? String ?: ""
                val uriString = obj["uriString"] as? String ?: ""
                val sizeBytes = (obj["sizeBytes"] as? Long) ?: 0L
                val detectedFormat = obj["detectedFormat"] as? String ?: ""
                if (name.isNotBlank() && uriString.isNotBlank()) {
                    result.add(
                        RecentFirmwareItem(
                            name = name,
                            uriString = uriString,
                            sizeBytes = sizeBytes,
                            detectedFormat = detectedFormat
                        )
                    )
                }
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        break
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
            return result
        }

        private fun parseObject(): Map<String, Any> {
            skipWhitespace()
            expect('{')
            skipWhitespace()
            val map = LinkedHashMap<String, Any>()
            if (peek() == '}') {
                pos++
                return map
            }
            while (pos < src.length) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                val value: Any = when (peek()) {
                    '"' -> parseString()
                    '-', in '0'..'9' -> parseLong()
                    else -> throw IllegalArgumentException("Unexpected value at $pos")
                }
                map[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        break
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
            return map
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = src.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseLong(): Long {
            val start = pos
            if (peek() == '-') pos++
            while (pos < src.length && src[pos] in '0'..'9') {
                pos++
            }
            return src.substring(start, pos).toLong()
        }

        private fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) {
                pos++
            }
        }

        private fun peek(): Char? = if (pos < src.length) src[pos] else null

        private fun expect(expected: Char) {
            if (pos >= src.length || src[pos] != expected) {
                throw IllegalArgumentException("Expected '$expected' at $pos")
            }
            pos++
        }
    }
}

class UnpackrPreferences internal constructor(
    private val dataStore: DataStore<Preferences>
) {
    constructor(context: Context) : this(context.unpackrDataStore)

    private object Keys {
        val RECENT_ITEMS_JSON = stringPreferencesKey("recent_items_json")
        val VERIFY_HASHES = booleanPreferencesKey("opt_verify_hashes")
        val STRICT_MODE = booleanPreferencesKey("opt_strict_mode")
        val SANITY_CHECK = booleanPreferencesKey("opt_sanity_check")
        val CONVERT_SPARSE_TO_RAW = booleanPreferencesKey("opt_convert_sparse_to_raw")
        val PARALLELISM = intPreferencesKey("opt_parallelism")
    }

    suspend fun loadRecentItems(): List<RecentFirmwareItem> {
        return try {
            val prefs = dataStore.data.first()
            RecentItemsSerializer.deserialize(prefs[Keys.RECENT_ITEMS_JSON])
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun saveRecentItems(items: List<RecentFirmwareItem>) {
        try {
            val encoded = RecentItemsSerializer.serialize(items)
            dataStore.edit { prefs ->
                prefs[Keys.RECENT_ITEMS_JSON] = encoded
            }
        } catch (_: Exception) {
        }
    }

    suspend fun clearRecentItems() {
        try {
            dataStore.edit { prefs ->
                prefs.remove(Keys.RECENT_ITEMS_JSON)
            }
        } catch (_: Exception) {
        }
    }

    suspend fun loadExtractionOptions(): ExtractionOptions {
        return try {
            val prefs = dataStore.data.first()
            ExtractionOptions(
                verifyHashes = prefs[Keys.VERIFY_HASHES] ?: true,
                strictMode = prefs[Keys.STRICT_MODE] ?: false,
                sanityCheck = prefs[Keys.SANITY_CHECK] ?: true,
                convertSparseToRaw = prefs[Keys.CONVERT_SPARSE_TO_RAW] ?: true,
                parallelism = (prefs[Keys.PARALLELISM] ?: 4).coerceIn(1, 8)
            )
        } catch (_: Exception) {
            ExtractionOptions()
        }
    }

    suspend fun saveExtractionOptions(options: ExtractionOptions) {
        try {
            dataStore.edit { prefs ->
                prefs[Keys.VERIFY_HASHES] = options.verifyHashes
                prefs[Keys.STRICT_MODE] = options.strictMode
                prefs[Keys.SANITY_CHECK] = options.sanityCheck
                prefs[Keys.CONVERT_SPARSE_TO_RAW] = options.convertSparseToRaw
                prefs[Keys.PARALLELISM] = options.parallelism
            }
        } catch (_: Exception) {
        }
    }
}
