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

package com.bloomberg.selekt.jdbc.driver

import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

internal class JdbcDataSourceConfigurationSnapshotTest {
    @Test
    fun concurrentUpdatesCannotProduceSettingsThatNeverExistedTogether() {
        val keys = mutableListOf<String>()
        val source = SelektDataSource(captureSnapshots(keys)).apply {
            databasePath = ":memory:"
            busyTimeout = 0
            mmapSizeBytes = 0L
        }
        val updating = AtomicBoolean(true)
        val started = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val updates = executor.submit {
            var next = 1
            while (updating.get()) {
                source.busyTimeout = next
                source.mmapSizeBytes = next.toLong()
                started.countDown()
                ++next
            }
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            repeat(2_000) {
                assertFailsWith<SQLException> { source.connection }
            }
        } finally {
            updating.set(false)
            executor.shutdown()
            try {
                updates.get(5, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
                source.close()
            }
        }
        assertEquals(2_000, keys.size)
        keys.forEach { key ->
            val busyTimeout = key.substringAfter("&busyTimeout=").substringBefore('&').toLong()
            val mmapSize = key.substringAfter("&mmapSizeBytes=").substringBefore('&').toLong()
            // Setters are independent updates, not a batch: after the first setter, busyTimeout is one ahead.
            // A snapshot must match an actual intermediate state or the state after both setters have completed.
            assertTrue(busyTimeout == mmapSize || busyTimeout == mmapSize + 1L, "Incoherent settings snapshot: $key")
        }
    }

    @Test
    fun keyReplacementWaitsForRequestWhileConnectionSettingsCanChange() {
        val keys = mutableListOf<String>()
        val snapshotTaken = CountDownLatch(1)
        val resumeCreation = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val cache = captureSnapshots(keys) {
            if (first.compareAndSet(true, false)) {
                snapshotTaken.countDown()
                check(resumeCreation.await(5, TimeUnit.SECONDS)) { "Timed out waiting to resume acquisition" }
            }
        }
        val source = SelektDataSource(cache).apply {
            databasePath = ":memory:"
            mmapSizeBytes = 1_048_576L
            setEncryption(EncryptionKeySource.Literal("old-key".padEnd(32, '!').toCharArray()))
        }
        val executor = Executors.newFixedThreadPool(2)
        val pending = executor.submit { assertFailsWith<SQLException> { source.connection } }
        try {
            assertTrue(snapshotTaken.await(5, TimeUnit.SECONDS))
            source.mmapSizeBytes = 2_097_152L
            val rotationStarted = CountDownLatch(1)
            val rotation = executor.submit {
                rotationStarted.countDown()
                source.setEncryption(EncryptionKeySource.Literal("new-key".padEnd(32, '!').toCharArray()))
            }
            assertTrue(rotationStarted.await(5, TimeUnit.SECONDS))
            assertFailsWith<TimeoutException>("Key replacement must wait for the in-flight request") {
                rotation.get(200, TimeUnit.MILLISECONDS)
            }
            resumeCreation.countDown()
            pending.get(5, TimeUnit.SECONDS)
            rotation.get(5, TimeUnit.SECONDS)
            assertFailsWith<SQLException> { source.connection }
            assertEquals(2, keys.size)
            assertTrue(keys[0].contains("&mmapSizeBytes=1048576&"))
            assertTrue(keys[1].contains("&mmapSizeBytes=2097152&"))
            assertTrue(keys.all { it.contains("&keyHash=") })
            assertNotEquals(keys[0].substringAfter("&keyHash="), keys[1].substringAfter("&keyHash="))
        } finally {
            resumeCreation.countDown()
            executor.shutdownNow()
            source.close()
        }
    }

    private fun captureSnapshots(keys: MutableList<String>, beforeFailure: () -> Unit = {}): SharedDatabaseCache =
        mock<SharedDatabaseCache>().also { cache ->
            doAnswer { invocation ->
                keys.add(invocation.getArgument(0))
                beforeFailure()
                // Observe snapshots without opening a native database for each changing configuration.
                throw SQLException("Snapshot captured")
            }.whenever(cache).acquire(any(), any(), any())
        }
}
