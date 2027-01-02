/*
 * Copyright 2027 Bloomberg Finance L.P.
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

package com.bloomberg.selekt.jdbc.result

private const val ASCII_LIMIT = 128
private const val ASCII_CASE_BIT = 32

/** Reject different ASCII suffixes before comparing a shared prefix; retain Unicode ignore-case semantics. */
internal fun columnLabelsEqual(name: String, label: String): Boolean = when {
    name.length != label.length -> false
    name.isEmpty() -> true
    else -> {
        val lastName = name.last().code
        val lastLabel = label.last().code
        (lastName or ASCII_CASE_BIT == lastLabel or ASCII_CASE_BIT ||
            lastName >= ASCII_LIMIT || lastLabel >= ASCII_LIMIT) &&
            (name == label || name.equals(label, ignoreCase = true))
    }
}

/**
 * Exact schema spellings use a HashMap and String's cached hash. Other spellings use a case-folded
 * primitive index without creating strings. Both paths return the first case-insensitive match.
 * Only result column names are retained, so arbitrary caller spellings and misses cannot grow the cache.
 * Access is serialized by the owning result set's operation lock.
 */
internal class JdbcColumnLabelIndex(private val names: Array<out String>) {
    private companion object {
        const val HASH_MAP_LOAD_FACTOR = 0.75f
        const val HASH_OFFSET_BASIS = -2_128_831_035
        const val HASH_MULTIPLIER = 16_777_619
        const val HASH_SPREAD_SHIFT = 16

        fun foldedHash(value: String): Int {
            var hash = HASH_OFFSET_BASIS
            var offset = 0
            while (offset < value.length) {
                val codePoint = value.codePointAt(offset)
                hash = (hash xor Character.toLowerCase(Character.toUpperCase(codePoint))) * HASH_MULTIPLIER
                offset += Character.charCount(codePoint)
            }
            return hash xor (hash ushr HASH_SPREAD_SHIFT)
        }
    }

    private val folded = IntArray(Integer.highestOneBit((names.size - 1).coerceAtLeast(1)) shl 2)
    private val exact = HashMap<String, Int>((names.size / HASH_MAP_LOAD_FACTOR).toInt() + 1)

    init {
        names.forEachIndexed { index, name ->
            val slot = foldedSlot(name)
            if (folded[slot] == 0) {
                folded[slot] = index + 1
            }
            exact.putIfAbsent(name, folded[slot] - 1)
        }
    }

    fun indexOf(label: String): Int = exact[label] ?: folded[foldedSlot(label)] - 1

    private fun foldedSlot(label: String): Int {
        val mask = folded.size - 1
        var slot = foldedHash(label) and mask
        while (folded[slot] != 0 && !names[folded[slot] - 1].equals(label, ignoreCase = true)) {
            slot = slot + 1 and mask
        }
        return slot
    }
}
