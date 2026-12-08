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

package com.bloomberg.selekt.jdbc.statement

/**
 * Candidate boundaries only: SQLite must accept a candidate before it is executed (notably for triggers).
 * Empty statements remain attached to the next candidate so the original trigger syntax is preserved.
 */
internal fun String.sqlScriptFragments(): List<String> {
    val fragments = mutableListOf<String>()
    var start = 0
    var index = 0
    var hasSql = false
    while (index < length) {
        when {
            startsWith("--", index) -> index = indexOf('\n', index + 2).takeIf { it >= 0 } ?: length
            startsWith("/*", index) -> {
                val end = indexOf("*/", index + 2)
                index = if (end >= 0) { end + 2 } else { length }
            }
            this[index] == ';' -> {
                ++index
                if (hasSql) {
                    fragments.add(substring(start, index))
                    start = index
                }
                hasSql = false
            }
            this[index] in "'\"`[" -> {
                hasSql = true
                index = scriptQuotedEnd(index)
            }
            this[index] in " \t\n\r\u000C" -> index = scriptWhitespaceEnd(index)
            this[index] == '\uFEFF' -> ++index
            else -> {
                hasSql = true
                ++index
            }
        }
    }
    if (hasSql) {
        fragments.add(substring(start))
    }
    return fragments
}

// SQLite consumes vertical tabs only after another character has started a whitespace token.
private fun String.scriptWhitespaceEnd(start: Int): Int {
    var index = start + 1
    while (index < length && (this[index] == ' ' || this[index] in '\t'..'\r')) {
        ++index
    }
    return index
}

private fun String.scriptQuotedEnd(start: Int): Int {
    val opening = this[start]
    val closing = if (opening == '[') { ']' } else { opening }
    var index = start + 1
    while (index < length) {
        if (this[index] == closing) {
            if (opening != '[' && getOrNull(index + 1) == closing) {
                index += 2
            } else {
                return index + 1
            }
        } else {
            ++index
        }
    }
    return length
}
