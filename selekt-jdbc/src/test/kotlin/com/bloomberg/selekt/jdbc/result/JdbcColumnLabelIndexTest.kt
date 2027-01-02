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

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

internal class JdbcColumnLabelIndexTest {
    @Test
    fun narrowComparisonsRetainUnicodeAndPunctuationSemantics() {
        val labels = listOf("", "long_column1", "long_column2", "LONG_COLUMN2", "column[", "column{", "column@", "column`",
            "K", "\u212A", "I", "i", "\u0130", "\u0131", "\u03A3", "\u03C2", "\uD801\uDC00", "\uD801\uDC28")
        for (name in labels) {
            for (label in labels) {
                assertEquals(name.equals(label, ignoreCase = true), columnLabelsEqual(name, label), "$name / $label")
            }
        }
    }

    @Test
    fun warmedLookupsDoNotAllocateNormalizedStrings() {
        val bean = ManagementFactory.getThreadMXBean()
        assumeTrue(bean is ThreadMXBean && bean.isThreadAllocatedMemorySupported, "Requires allocation counters")
        bean as ThreadMXBean
        bean.isThreadAllocatedMemoryEnabled = true
        val index = JdbcColumnLabelIndex(Array(64) { "Column$it" })
        val labels = arrayOf("Column32", "COLUMN63", "column1", "missing")
        var checksum = 0
        repeat(100_000) { checksum += index.indexOf(labels[it and 3]) }
        val thread = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(thread)
        repeat(100_000) { checksum += index.indexOf(labels[it and 3]) }
        val allocated = bean.getThreadAllocatedBytes(thread) - before
        assertTrue(checksum > 0)
        assertTrue(allocated <= 100_000, "Cached label lookup allocated $allocated bytes for 100,000 calls")
    }

    @Test
    fun cachedLookupMatchesFirstCaseInsensitiveMatch() {
        val random = Random(1430)
        val alphabet = listOf("a", "A", "z", "Z", "i", "I", "\u0130", "\u0131", "\u212A", "k", "\u00DF", "\u1E9E",
            "\u03A3", "\u03C3", "\u03C2", "\uD801\uDC00", "\uD801\uDC28", "\uD83D\uDE00", "_", "9", "'")
        repeat(100) {
            val names = Array(random.nextInt(1, 257)) {
                buildString { repeat(random.nextInt(0, 8)) { append(alphabet.random(random)) } }
            }
            val index = JdbcColumnLabelIndex(names)
            for (name in names) {
                for (spelling in listOf(name, name.uppercase(Locale.ROOT), name.lowercase(Locale.ROOT), name + "missing")) {
                    assertEquals(name.equals(spelling, ignoreCase = true), columnLabelsEqual(name, spelling), spelling)
                    assertEquals(names.indexOfFirst { it.equals(spelling, ignoreCase = true) }, index.indexOf(spelling), spelling)
                }
            }
        }
    }

    @Test
    fun collisionsAndDuplicateSpellingsRetainTheFirstColumn() {
        val names = Array(256) { number ->
            buildString {
                repeat(8) { bit -> append(if (number and (1 shl bit) == 0) { "an" } else { "c0" }) }
            }
        }
        val index = JdbcColumnLabelIndex(names + names.map { it.uppercase(Locale.ROOT) })
        names.forEachIndexed { column, name ->
            assertEquals(column, index.indexOf(name))
            assertEquals(column, index.indexOf(name.uppercase(Locale.ROOT)))
        }
        assertEquals(-1, index.indexOf("missing"))
    }

    @Test
    fun emptyResultsHaveNoMatchingLabels() {
        assertEquals(-1, JdbcColumnLabelIndex(emptyArray()).indexOf(""))
    }
}
