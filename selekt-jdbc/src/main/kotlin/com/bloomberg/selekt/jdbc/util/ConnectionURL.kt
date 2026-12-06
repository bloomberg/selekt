/*
 * Copyright 2026 Bloomberg Finance L.P.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.bloomberg.selekt.jdbc.util

import java.net.URLDecoder
import java.net.URLEncoder
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.util.Properties

/**
 * Supported format: jdbc:sqlite:path/to/database.sqlite[?property=value&...]
 *
 * Supported properties:
 * - poolSize: Maximum connection pool size (integer)
 * - busyTimeout: SQLite busy timeout in milliseconds (integer)
 * - pageCacheSizeKiB: Approximate page-cache size per physical connection in KiB; applied as a negative SQLite
 *   `PRAGMA cache_size` value so SQLite interprets it as KiB rather than pages (positive integer)
 * - mmapSizeBytes: Maximum bytes to memory map per physical connection (non-negative long; 0 disables mmap)
 * - journalMode: SQLite journal mode (DELETE, WAL, MEMORY, etc.)
 * - foreignKeys: Enable foreign key constraints (true/false)
 *
 * @since 0.28.0
 */
@Suppress("TooGenericExceptionCaught")
internal class ConnectionURL private constructor(
    val databasePath: String,
    val properties: Properties
) {
    val isInMemoryDatabase: Boolean
        get() = databasePath == ":memory:" || databasePath.startsWith(SQLITE_FILE_URI_PREFIX) && (
            decodeSQLiteUriComponent(
                databasePath.substringBefore('#').substringBefore('?').removePrefix(SQLITE_FILE_URI_PREFIX)
            ) == ":memory:" || sqliteUriProperty(databasePath, "mode") == "memory"
            )

    val isReadOnly: Boolean
        get() = databasePath.startsWith(SQLITE_FILE_URI_PREFIX) && sqliteUriProperty(databasePath, "mode") == "ro"

    companion object {
        private const val SQLITE_FILE_URI_PREFIX = "file:"
        private const val JDBC_PREFIX = "jdbc:"
        private const val SELEKT_SUBPROTOCOL = "sqlite:"
        private const val FULL_PREFIX = "$JDBC_PREFIX$SELEKT_SUBPROTOCOL"
        private const val PROPERTY_KEY = "key"
        private val CAMEL_CASE_BOUNDARY = Regex("(?<=[a-z0-9])(?=[A-Z])")
        private val PROPERTY_NAME_SEPARATOR = Regex("[^A-Za-z0-9]+")
        private val SENSITIVE_PROPERTY_NAME_PARTS = setOf(
            "authorization",
            "credential",
            "credentials",
            "key",
            "passwd",
            "password",
            "pwd",
            "secret",
            "token"
        )
        private val SENSITIVE_COMPOUND_PROPERTY_NAMES = setOf(
            "accesstoken",
            "apikey",
            "clientsecret",
            "privatekey",
            "refreshtoken"
        )

        fun containsEncryptionKey(url: String): Boolean = rawPropertyNames(url).any { rawName ->
            runCatching { normalizePropertyName(rawName, url.startsWith("$FULL_PREFIX$SQLITE_FILE_URI_PREFIX")) }
                .getOrNull()
                ?.equals(PROPERTY_KEY, ignoreCase = true) == true
        }

        @JvmStatic
        fun parse(url: String): ConnectionURL {
            if (!url.startsWith(FULL_PREFIX)) {
                throw SQLException(
                    "Invalid JDBC URL format. Expected format: jdbc:sqlite:path/to/database.sqlite[?properties...]"
                )
            }
            return runCatching {
                parsePathAndProperties(url.substring(FULL_PREFIX.length)).run {
                    ConnectionURL(first, second)
                }
            }.getOrElse {
                throw if (it is SQLFeatureNotSupportedException) {
                    it
                } else {
                    SQLException("Failed to parse JDBC URL", it)
                }
            }
        }

        private fun rawPropertyNames(url: String): Sequence<String> {
            val visible = if (url.startsWith("$FULL_PREFIX$SQLITE_FILE_URI_PREFIX")) {
                url.substringBefore('#')
            } else {
                url
            }
            val queryStart = visible.indexOf('?')
            if (queryStart == -1 || queryStart == visible.lastIndex) {
                return emptySequence()
            }
            return visible.substring(queryStart + 1)
                .splitToSequence('&')
                .mapNotNull { parameter ->
                    val separator = parameter.indexOf('=')
                    parameter.takeIf { separator >= 0 }?.substring(0, separator)
                }
        }

        @JvmStatic
        fun isValidUrl(url: String?): Boolean {
            if (url == null || !url.startsWith(FULL_PREFIX)) {
                return false
            }
            val pathPart = url.substring(FULL_PREFIX.length)
            val questionMarkIndex = pathPart.indexOf('?')
            val databasePath = if (questionMarkIndex == -1) {
                pathPart
            } else {
                pathPart.substring(0, questionMarkIndex)
            }
            return databasePath.isNotBlank()
        }

        private fun parsePathAndProperties(urlPart: String): Pair<String, Properties> {
            val sqliteUri = urlPart.startsWith(SQLITE_FILE_URI_PREFIX)
            val visible = if (sqliteUri) { urlPart.substringBefore('#') } else { urlPart }
            val questionMarkIndex = visible.indexOf('?')
            val databasePath = if (questionMarkIndex == -1) {
                visible
            } else {
                visible.substring(0, questionMarkIndex)
            }
            require(databasePath.isNotBlank()) { "Database path cannot be empty" }
            if (databasePath.startsWith(":resource:")) {
                throw SQLFeatureNotSupportedException("Classpath resource JDBC URLs are not supported", "0A000")
            }
            if (urlPart.startsWith(SQLITE_FILE_URI_PREFIX)) {
                rejectDuplicateModeParameters(urlPart)
            }
            val properties = Properties()
            if (questionMarkIndex != -1 && questionMarkIndex < visible.length - 1) {
                parseQueryString(visible.substring(questionMarkIndex + 1), properties, sqliteUri)
            }
            return (if (urlPart.startsWith(SQLITE_FILE_URI_PREFIX)) { urlPart } else { databasePath }) to properties
        }

        private fun rejectDuplicateModeParameters(path: String) {
            val modeCount = path.substringBefore('#').substringAfter('?', "")
                .splitToSequence('&')
                .count { decodeSQLiteUriComponent(it.substringBefore('=')) == "mode" }
            if (modeCount > 1) {
                throw SQLFeatureNotSupportedException("Duplicate SQLite URI mode parameters are not supported", "0A000")
            }
        }

        private fun sqliteUriProperty(path: String, name: String): String? = path.substringBefore('#')
            .substringAfter('?', "").splitToSequence('&').mapNotNull { parameter ->
                val separator = parameter.indexOf('=')
                if (separator > 0) {
                    decodeSQLiteUriComponent(parameter.substring(0, separator)) to
                        decodeSQLiteUriComponent(parameter.substring(separator + 1))
                } else {
                    null
                }
            }.lastOrNull { it.first == name }?.second

        private fun decodeSQLiteUriComponent(value: String): String {
            // SQLite accepts literal malformed escapes and '+'; URLDecoder uses stricter form rules.
            val escaped = buildString(value.length) {
                value.forEachIndexed { index, character ->
                    when {
                        character == '+' -> append("%2B")
                        character == '%' && !(value.getOrNull(index + 1).isAsciiHexDigit() &&
                            value.getOrNull(index + 2).isAsciiHexDigit()) -> append("%25")
                        else -> append(character)
                    }
                }
            }
            return URLDecoder.decode(escaped, Charsets.UTF_8).substringBefore('\u0000')
        }

        private fun Char?.isAsciiHexDigit(): Boolean =
            this != null && (this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F')

        private fun parseQueryString(queryString: String, properties: Properties, sqliteUri: Boolean) {
            queryString.split('&').forEach { param ->
                val index = param.indexOf('=')
                if (index != -1) {
                    val key = normalizePropertyName(param.substring(0, index).trim(), sqliteUri)
                    if (key.isNotEmpty()) {
                        properties.setProperty(
                            key,
                            param.substring(index + 1).trim().let {
                                if (sqliteUri) {
                                    decodeSQLiteUriComponent(it)
                                } else {
                                    URLDecoder.decode(it, Charsets.UTF_8)
                                }
                            }
                        )
                    }
                }
            }
        }

        private fun normalizePropertyName(name: String, sqliteUri: Boolean = false): String {
            val decodedName = if (sqliteUri) {
                decodeSQLiteUriComponent(name).trim()
            } else {
                URLDecoder.decode(name, Charsets.UTF_8).trim()
            }
            return if (decodedName.equals(PROPERTY_KEY, ignoreCase = true)) {
                PROPERTY_KEY
            } else {
                decodedName
            }
        }

        private fun isSensitivePropertyName(name: String): Boolean {
            val parts = CAMEL_CASE_BOUNDARY.split(name)
                .flatMap(PROPERTY_NAME_SEPARATOR::split)
                .filter(String::isNotEmpty)
                .map(String::lowercase)
            val compactName = parts.joinToString("")
            return parts.any(SENSITIVE_PROPERTY_NAME_PARTS::contains) ||
                compactName in SENSITIVE_COMPOUND_PROPERTY_NAMES
        }
    }

    fun getProperty(key: String): String? = properties.getProperty(key)

    fun getProperty(key: String, defaultValue: String): String = properties.getProperty(key, defaultValue)

    fun getBooleanProperty(
        key: String,
        defaultValue: Boolean = false
    ): Boolean = properties.getStrictBooleanProperty(key, defaultValue)

    fun getIntProperty(
        key: String,
        defaultValue: Int = 0
    ): Int = (properties.getProperty(key) ?: return defaultValue).toInt()

    override fun toString(): String = if (databasePath.startsWith(SQLITE_FILE_URI_PREFIX)) {
        val uri = databasePath.substringBefore('#')
        val queryStart = uri.indexOf('?')
        if (queryStart == -1) {
            "$FULL_PREFIX$uri"
        } else {
            "$FULL_PREFIX${uri.substring(0, queryStart + 1)}" +
                uri.substring(queryStart + 1).split('&').joinToString("&") { parameter ->
                    val name = parameter.substringBefore('=')
                    if ('=' in parameter && isSensitivePropertyName(decodeSQLiteUriComponent(name))) {
                        "$name=***"
                    } else {
                        parameter
                    }
                }
        }
    } else {
        "$FULL_PREFIX$databasePath" +
            "${if (properties.isNotEmpty()) { "?" } else { "" } }${propertiesToQueryString()}"
    }

    private fun propertiesToQueryString(): String = properties.entries.joinToString("&") { (key, value) ->
        val name = URLEncoder.encode(key as String, "UTF-8")
        if (isSensitivePropertyName(key)) {
            "$name=***"
        } else {
            "$name=${URLEncoder.encode(value.toString(), "UTF-8")}"
        }
    }
}
