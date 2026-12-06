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

package com.bloomberg.selekt

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import javax.annotation.concurrent.NotThreadSafe

/**
 * An explicitly owned database session. Operations and transaction state remain bound to this session.
 *
 * Closing a session rolls back any active transaction before releasing its database reference.
 *
 * @since 1.1.1
 */
@NotThreadSafe
class SQLDatabaseSession internal constructor(
    private val database: SQLDatabase,
    internal val session: SQLSession
) : Closeable {
    private val closed = AtomicBoolean(false)

    @get:JvmSynthetic
    val isActiveOnCurrentThread: Boolean
        get() = database.isSessionActive(session)

    /**
     * Runs [block] with this session selected for the duration of the call.
     */
    @JvmSynthetic
    fun <T> execute(block: SQLDatabase.() -> T): T {
        check(!closed.get()) { "Database session is closed." }
        return database.withSession(session, block)
    }

    /**
     * Begins a deferred transaction on the current executor, if retained; otherwise borrows a reader or, for a
     * single-connection pool, the primary. Existing executor leases must stay pinned to preserve their statement state.
     */
    @JvmSynthetic
    fun beginReadOnlyTransaction() {
        execute { session.beginReadOnlyTransaction() }
    }

    /**
     * Retains the primary connection until this session closes. Subsequent operations use that connection,
     * preserving TEMP schemas, attachments and connection-scoped settings across transaction boundaries.
     * Other sessions wait for the primary according to the pool's borrow timeout.
     */
    @JvmSynthetic
    fun pinPrimaryConnection() {
        execute { session.pinPrimaryConnection("") }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                database.withSession(session) {
                    try {
                        session.abortTransaction()
                    } finally {
                        session.releasePinnedPrimary()
                    }
                }
            } finally {
                database.release()
            }
        }
    }
}
