Change Log
==========

## Version 1.7.7

* Apply JDBC journal mode to native connections.
* Preserve JDBC manual transaction snapshots.
* Report actual JDBC INSERT update counts.
* Keep JDBC writes on the primary while readers remain open.
* Bound JDBC primary connection waits by the busy timeout.
* SQLCipher 4.22.0.
* Support boxed numeric, BigDecimal and temporal targets in JDBC getObject.
* Route JDBC SQL transaction commands through the managed session.
* Serialize JDBC operations sharing a connection.
* Match SQLite integer-prefix conversion when reading JDBC text as int.
* Preserve JDBC BigDecimal precision and scale without expanding large exponents.
* Reduce JNI BLOB binding allocation and copying.
* Preserve SQLite file URI modes, read-only access and memory database lifetimes in JDBC.
* Reduce JDBC numeric and JNI UTF-8 binding allocations.
* Allow sequential JDBC transaction handoff between threads.
* Report boxed classes and schema attributes in result metadata.

## Version 1.7.6

* OpenSSL 3.5.10.
* Roll back all transaction state when closing an owned session.
* Make vec1 searches see pending transaction writes.
* Preserve scoped FFM allocations across reentrant callbacks.
* Exercise JDBC concurrency and crash recovery.
* Preserve encoded SQLite memory databases in connection pools.
* Wake saturated connection-pool borrowers on close.
* Check out the exact release revision before submodules.
* Apply SQLite collations before vec1 top-K selection.
* Preserve full vectors when rebuilding an existing flat index.
* Preserve SQLite 64-bit LIMIT semantics in vec1.
* Use standard UTF-8 for JNI SQLite strings.

## Version 1.7.5

* Configure mmap on every pooled JDBC connection; allow mappings up to 64 GiB on 64-bit builds.
* Fix JDBC compatibility with Hibernate, jOOQ and HikariCP.
* SQLCipher 4.21.0.

## Version 1.7.4

* Fix vec1 zero-dimension fuzz crash.
* Publish Sigstore bundles alongside Maven Central release artifacts.
* Fix JDBC reader initialisation and WAL checkpoints.

## Version 1.7.3

* Harden release build inputs.
* Close mutex cancellation enqueue window.
* Exclusively lease cached prepared statements.
* Freeze raw statement session ownership.
* Close failed SQLite open handles.
* Clean up native listener after failed transaction begin.
* Release freed Blob backing storage.
* Validate native output holders.
* Check vec1 K-means scratch sizing.
* Validate batch row arity.
* Reject embedded NUL in native C strings.
* Honour array batch ranges.
* Limit in-memory database pools.
* Reject SQL arguments on prepared statements.
* Reconcile progress handlers on connection creation.
* SQLCipher 4.20.0.
* Finalise pending vec1 writers before rebuild.
* Check PQ training chunk sizes.
* Bound no-index metadata IN groups.
* Return no-index nearest-neighbour distances.
* Honour interruption during vec1 training.
* Pad residual vectors during integrity checks.
* Invalidate rolled-back vec1 caches.
* Distinguish rowids from pending tombstones.
* Stabilise finite vector distance arithmetic.
* Harden vec1 fuzz harness inputs and storage.
* Honour interruption during vec1 training.

## Version 1.7.2

* Advance CLOB character stream writes.
* Release pooled batch result arrays.
* Honour SQLite parameter slot numbering.
* Block schema attachment on read-only JDBC connections.
* Handle SQL comments during statement classification.
* Bound streaming BLOB transfer buffers.
* Wipe transferred database keys on failure.
* Clear stale objects on primitive rebinding.
* Honour zero-length BLOB stream reads.
* Bound retained JDBC connection warnings.
* Prevent raw transaction state desynchronization.

## Version 1.7.1

* OpenSSL 3.5.9.
* Preserve JDBC SQLSTATEs and avoid needless write transactions.
* Configure JDBC foreign keys through a typed database API.
* Add the SQLITE_SCHEMA result code constant.
* Add SQLite Session change-capture bindings.
* Bound primary connection borrowing.

## Version 1.7.0

* Enable UPDATE and DELETE LIMIT support.
* Enable SQLite percentile aggregate functions.
* Enable SQLite dbstat virtual table.
* Enable full SQLite column metadata support.
* Accept more database key lengths at the JVM API layer.

## Version 1.6.10

* Optimise FFM downcalls when callbacks are inactive.
* Reduce connection pool lock contention.
* Reduce query-path allocation overhead.
* Add runtime AVX2/FMA dispatch for vec1 on x86-64.
* Enable SQLite PGO on Linux and macOS.
* Configurable page cache size.

## Version 1.6.9

* Fix JDBC prepared statement handle reuse.
* Return caller-owned JDBC batch results by default.

## Version 1.6.8

* Optimise adaptive JNI text reads in JDBC cursors.

## Version 1.6.7

Replayed release of 1.6.6.

## Version 1.6.6

* Optimise short ARM64 JNI text reads with NEON.
* Optimise x86-64 JNI text reads with SSE2.
* Optimise Java 25 FFM text reads with reusable buffers.
* Optimize Java 25 FFM text reads with adaptive native batching.

## Version 1.6.5

* Support Java 11 backend selection in selekt-jvm.

## Version 1.6.4

* Report refillable cursors as scroll-sensitive.
* Pre-size native cursor window buffers.

## Version 1.6.3

* Reuse progress-handler infrastructure per connection.
* Audit restricting critical SQLite downcalls to safe operations.
* Optimize JDBC typed result getters.
* Cache column-label indexes for wide result sets.

## Version 1.6.2

* Preserve slab allocations during SQL preparation.
* Pack chunked parameter rows for direct batch binding.
* Avoid primitive boxing in cursor refills and batch execution.

## Version 1.6.1

* Optimize FFM column byte copying.

## Version 1.6.0

* Bound scrollable cursor memory.
* Normalize SQL statement trace logging.
* Prevent stale OpenSSL artifact mixing.

## Version 1.5.1

* Reject invalid JDBC foreign key configuration.
* Harden PRAGMA validation and schema quoting.
* Harden SQL fragment handling.
* Improve Android open helper key lifecycle.

## Version 1.5.0

* Support JDBC on Java 11 using JNI.

## Version 1.4.6

* Reuse JDBC batch success arrays across pooled statements.
* Reuse retained batch parameter chunks.
* Release idle JDBC database caches.

## Version 1.4.5

* Reject oversized vec1 index entry counts.
* Validate persisted vec1 vector dimensions.
* Bound vec1 metadata list parsing.

## Version 1.4.4

* Publish CycloneDX SBOMs.
* SQLCipher 4.19.0.
* Enforce JDBC stream length limits.
* Release progress handlers on unregister.
* Fix JDBC metadata pattern ReDoS.

## Version 1.4.3

* Reset JDBC prepared statements before returning them to the pool, access allocation-free.
* Lazily grow vec1 result heaps.
* Reject sparse JDBC BLOB writes.

## Version 1.4.2

* Abort streaming cursors after vec1 model rebuild.
* Wipe reusable native transfer buffers.
* Validate native secret capacity before key access.
* Validate cursor window ownership before native free.
* Bound vec1 metadata buffers and block accounting.

## Version 1.4.1

* Reuse prepared statement buffers for Java 25 ASCII binds.
* Reduce Java 25 BLOB bind allocations with scoped slab copies.

## Version 1.4.0

* Avoid heap allocations for short ASCII binds.
* Materialize scrollable cursors in one pass.
* Add bounded-memory incremental BLOB batch writes.

## Version 1.3.3

* Validate index blobs before rowid lookup in vec1.
* In vec1 protect shadow tables in defensive mode.
* Validate vec1 progress callback names.
* Preserve unscanned buckets during streaming in vec1.
* Validate vec1 list IDs before encoding metadata rowids.
* Bound and linearly group vec1 metadata filters.
* Prevent vec1 training vector counter overflow.
* Validate thread count types and bounds in vec1.
* Validate native secret capacity before storing bytes.
* Optimistic ASCII binding, preserve length-aware UTF-8 text across SQLite runtimes.

## Version 1.3.2

* Snapshot and clear SupportSQLiteOpenHelperFactory.
* Avoid argument copies in JDBC prepared execution.
* Release streaming cursor resources on exhaustion.
* Fix vec1 heap overflow.
* Fix vec1 model codebook bounds.
* Reject non-finite vectors safely in vec1.
* Reject residual vec1 models without valid buckets.
* Fix vec1 padded PQ query over-read.
* Removed the redundant Vec1Tab typedef.
* Validate vec1 numeric conversions.
* Zero unused vec1 PQ block slots.

## Version 1.3.1

* Stream read-only auto-commit JDBC queries.
* Fix FFM cursor window deallocation.
* Fix vec1_train integer overflow in model sizing.
* OpenSSL 3.5.8.
* Validate database status result holders.
* Prevent heap overflow when freeing secrets.

## Version 1.3.0

* Preserve empty BLOBs in native cursor windows.
* Prevent JDBC URL secrets from leaking into diagnostics.
* Detach FFM callbacks before closing their arenas.
* Return defensive snapshots from the encryption key getter.
* Clear copied prepared-statement parameters after writes.
* Validate JDBC LOB ranges before integer narrowing.
* Clear primitive values from recycled parameter rows.

## Version 1.2.4

* Validate vec1 base vectors before native transforms.
* Enable JDBC cancellation without query timeouts.
* Harden JNI and FFM byte-array handling.
* Enforce JDBC row limits without rewriting SQL.
* Serialize DataSource connection creation with close.

## Version 1.2.3

* Add Linux native fuzzing with ASan and UBSan.
* Close dependent results sets.

## Version 1.2.2

* Free expanded SQL allocations.
* Simplify JDBC connection session ownership.
* Use SQLite parameter metadata in JDBC statements.
* Force single-connection pools for private memory databases.
* Contain exceptions in Java 25 FFM callbacks.
* Harden vec1 against malformed inputs.
* Harden FFM callback failure containment.

## Version 1.2.1

* Simplify JDBC transaction ownership tracking.
* Further redact all keying pragmas from statement traces.
* Keep progress handler callbacks alive until connection close.

## Version 1.2.0

* Support Room BundledSQLiteDriver.
* Close prepared statement result sets before pooling.
* Bind JDBC max-row limits as query parameters.
* Enforce JDBC read-only mode across query and unwrap paths.

## Version 1.1.1

* Optimise empty strings in native cursor window.
* Avoid duplicate cursor lookups for text streams.
* Enforce transaction isolation per JDBC connection.

## Version 1.1.0

* Zero JDBC key bytes on encoding failure, support encryption via JDBC data source only.
* Prevent retrying database open with destroyed encryption key.
* Harden raw-key handling across JNI and FFM backends.
* Optimise JDBC text stream access.
* Native cursor window.

## Version 1.0.5

* Fix vec1 heap overflow from unvalidated meta list counts.
* Fix vec1 integer overflow in model decode leading to heap overflow.

## Version 1.0.4

* Gradle 9.7.1.
* Fix key rotation race in SelektDataSource and validate against all-zero keys.
* Synchronize progress handler registration to prevent races with in-flight queries.
* Fix vec1_train heap overflow on oversized vectors.

## Version 1.0.3

* Fix prepareV2 non-ASCII UTF-8 byte length.
* Prevent LRU cache from finalizing in-use prepared statements.
* Guard yieldTransaction against releasing pooled connection with open (forward-only) cursors.

## Version 1.0.2

* SQLCipher 4.18.0.
* Distinguish ROLLBACK TRANSACTION from ROLLBACK TO savepoint.
* Store database keys off the Java heap.

## Version 1.0.1

* Configure GitHub Actions token permissions.
* Pin GitHub Action versions.
* Move ChunkedParameterRows.kt into selekt-java.
* Facilitate blob streaming via JdbcConnection.
* Normalize case-insensitive matching of the JDBC 'key' property.
* Derive JDBC connection-cache key hashes with a per-process HMAC salt.
* Zero abandoned UTF-8 key-encoding buffers in KeyEncoding and KeyHashing.

## Version 1.0.0

* First stable release.

## Version 0.35.6

* Gradle 9.7.0.
* Kotlin 2.4.10.

## Version 0.35.5

* Zero SQLiteOpenHelper key copy on close when database never opened.

## Version 0.35.4

* SQLCipher 4.17.0.
* mimalloc 3.3.2.

## Version 0.35.3

* Move group declaration to gradle.properties.
* Avoid taking extra key copy when sizing segment.
* Gradle 9.6.1.
* Zero all BatchChunks on JdbcPreparedStatement.clearBatch.

## Version 0.35.2

* Simplify version handling by delegating to Gradle conventions.
* Add windows-aarch64 native build target.

## Version 0.35.1

* Wire Android CancellationSignal through Selekt's SupportSQLiteDatabase.query.

## Version 0.35.0

* Sanitise declared column type in DatabaseMetaData.getColumns.
* Release SharedDatabase if JdbcConnection construction fails.
* Implement JdbcStatement.cancel() and setQueryTimeout.
* Reject explicit credentials in Jdbc.SelektDataSource.

## Version 0.34.3

* Fix close pool race between JdbcConnection.close() and statement return.
* OpenSSL 3.5.7.

## Version 0.34.2

* Throw SQLException for out-of-range JDBC Blob positions.
* Route all JdbcConnection.prepareStatement overloads through the pool.

## Version 0.34.1

* Fix hex-prefixed JDBC encryption keys decoding inconsistently between `SelektDriver` and `SelektDataSource`.
* Fix lock-free cache race in `SelektDataSource.getOrCreateDatabase`.

## Version 0.34.0

* SQLCipher 4.16.0.
* Prepare SQLite3 extensions support, start with vec1.

## Version 0.33.2

* Synchronize callback registries in ExternalSQLite.
* Fix callback stub lifecycle with per-registration arenas.
* Redact JDBC key from malformed URL parse error.

## Version 0.33.1

* Use static memory segment when getting confined Strings.
* Simple JDBC blobs support.
* Use native handles with SQLite overloads, save creating MemorySegments.

## Version 0.33.0

* Replace raw SQL upsert with parameterised ContentValues API.
* Perform a full integrity check.
* Allocate from slab arena if text is ASCII.
* Bind as primitives to save boxing.

## Version 0.32.1

* Add Xerial reused statement benchmarks.
* Save an SQLite strlen scan when binding text.
* Return empty byte array from columnBlob when length is zero.
* Fix JDBC driver version so that it matches Selekt's.
* Remove use of Experimental annotation.
* Remove maxCachedDatabases.
* JDBC shared key hashing.
* Defensive-copy encryption key in openOrCreateDatabase.
* Validate encryption key length eagerly in SelektDataSource.
* Prevent SQLiteOpenHelper.close() from opening the database.
* Add SQLiteDbConfig enum for typed databaseConfig calls.
* Publish single uber SQLCipher .jar.
* Add ISQLiteOpenHelper.readableDatabase.

## Version 0.32.0

* Gradle 9.5.0.
* Windows (amd64) support.

## Version 0.31.1

Replaying release of 0.31.0.

## Version 0.31.0

* Use critical(false) for FFM downcalls that don't access JVM heap.
* Combined native reset and clear.
* Start using withScopedArena for Iterables and Sequences.
* Add linux-aarch64 native build support.

## Version 0.30.5

* Zero key material in slab immediately after sqlite3_key.
* Log exception message at debug when closing JdbcConnection.

## Version 0.30.4

* Check key length in JDBC.
* Zero encryption key from all JDBC Properties immediately on extraction.
* Escape GLOB metacharacters in JdbcDatabaseMetaData.getTables.
* Honour length parameter and bound stream reads in JdbcPreparedStatement.

## Version 0.30.3

### Fixes

* Replace synchronized with ReentrantLock to avoid virtual thread pinning.
* Add deferred transactions.
* Fix concurrent reads during writes and WAL checkpoint blocking.
* Reuse the success array in JdbcPreparedStatement.
* Simplify ExternalSqlite.bindBlob, skip arena for zero-length.
* Save an arena usage in ExternalSQLite.MemorySegment.getConfinedString.
* Use Scoped Arenas in Java 25 ExternalSQLite.
* Replace runCatching with try-catch in JdbcResultSet getters to eliminate boxing.
* Use Int over Long in convertToSQLite for sub-64-bit types.
* Fix integer overflow in SQLPreparedStatement busy-retry deadline.

## Version 0.30.2

### Fixes

* Pool JdbcPreparedStatements.

## Version 0.30.1

### Fixes

* Increase default JDBC default batch chunk size to 1024 (from 128).
* Save an internal bounds check when trimming SQL.
* Periodically generate JMH benchmarks.
* Route batch execution through Iterable instead of Sequence.
* Use the same Arena for a JDBC row binding.

## Version 0.30.0

### Fixes

* Save bindArgs array allocation in JdbcPreparedStatement.
* JDBC forward-only query optimisation.
* Replace use of runCatching where we return boxed primitives as a result on the hotpath.
* Eliminate per-execution type conversion in JdbcPreparedStatement bind path.
* Replace runCatching with try-catch in releasePreparedStatement to avoid Result boxing.
* Replace sequence coroutine with plain iterator in batch execution.

### Features

* Support sqlite3_db_config.
* Support database interrupts and progress handlers.

## Version 0.29.16

### Fixes

* Close the database connection on sqlite3_open_v2 failure.
* Clear pending exception on GetMethodID failure in commitHook.
* Delete localRef in sqlite3_jni.commitHook.
* Check sqlite3_initialize succeeds in sqlite3_jni.nativeInit.
* AutoByteArray is explicitly non-movable and non-copyable.
* Fix increment in SQLiteDatabase page count when calculating maximum size.
* Fix clamp for trimming memory when running low.
* Throw original exception when attempting to initialise a connection.
* Use existing pin to save copy of SQLite blob.
* Take defensive copy of key in SQLiteDatabase.
* Save an Array allocation when writing to chunks in JdbcPreparedStatement.
* Fix ForwardCursor index offset.
* Simplify SQLConnectionTest by removing Answer.

## Version 0.29.15

### Fixes

* Delete the localRef in initThrowableClasses.
* Use SetLongArrayRegion in updateHolder for 32-bit platforms.
* Case insensitive string comparison in sqlite3_jni.traceV2.
* Pair AttachCurrentThread with DetachCurrentThread in commit/rollback hook callbacks.
* Use explicit_bzero for key scrubbing in JNI.

## Version 0.29.14

### Fixes

* Free commit hook listener in closeV2.
* Fix potential sqlite3_jni.blobRead and .blobWrite underflow.
* Unload global throwables in JNI.
* Fix cleaning partially initialised exception classes in JNI.
* Redact JNI trace key logs for our rawKey.

## Version 0.29.13

### Fixes

* Sanity check pragma values in selekt-java.
* Fix bounds checks in SQLBlobInputStream and SQLBlobOutputStream.
* Escape meta-characters in JdbcDatabaseMetaData.
* Remove file encryption key support from JDBC.
* Always write JDBC batch parameters regardless of slot state.
* Set query_only pragma for JdbcConnection.
* Harden CommonObjectPoolTest.scheduledEviction test.
* Pass encryption key directly when creating JDBC database.
* Fix runtime shutdown of shared JDBC database.
* Move JdbcConnection timeout validation.
* Apply JDBC maximum rows in queries.

## Version 0.29.12

### Fixes

* Scrub entries from JDBC connection properties.
* Close JdbcStatements.
* Fix more potential null returns in JNI layer.
* Emit safe URL from JDBC connect exception.
* Fix query in JdbcDatabaseMetaData.getIndexInfo.
* Zero key in SelektDataSource.
* Optional maximum database cache size in SelektDriver.
* Fix counting in JdbcPreparedStatement.setClob.
* Fix double writes in JdbcClob.
* Sanitise values in JdbcDatabaseMetaData.
* Save critical calls in sqlite3_jni.prepareV2 on failure.
* Check blobRead and blobWrite bounds in sqlite3_jni.cpp.
* Check for pending Java exception in sqlite3_jni.commitHookCallback.
* Fix potential null return when calling FindClass to throw Java exception from JNI.
* Fix SystemProperties_get in native_mocks by checking for null return from GetStringUTFChars.
* Handle potential allocation failure in commitHook.
* Fix bounds check in sqlite3_jni.blobRead and .blobWrite.
* Guard sqlite3_jni.blobOpen write to holder.
* Fix sqlite3_jni.errorMessage potentially passing null.
* Fix potentially passing null in sqlite3_jni.sql.
* Fix commitHook potentially throwing across boundary.
* Fix deleting the context in sqlite3_jni.freeCommitListener.
* Save NewGlobalRef call if FindClass should fail in sqlite3_jni.initThrowableClasses.
* Fix logging trace profile in sqlite3_jni.traceV2.
* Return JNI_ERR from JNI_OnLoad if initThrowableClasses fails.

## Version 0.29.11

### Fixes

* Fix possible null NewGlobalRef listener reference in commitHook.
* Ensure JdbcConnection calls release on a shared database when closing.

## Version 0.29.10

### Fixes

* Add a null check in sqlite3_jni.newByteArray.
* Initialise sqlite3_blob pointer to null.
* Guard against OOM in AutoJByteArray and null return from GetByteArrayElements.
* Check for null return from GetByteArrayElements in blobRead and blobWrite.

## Version 0.29.9

### Fixes

* Fix column append in Database.upsert.
* Free expanded SQL string from sqlite3_expanded_sql.
* Fix reading multiple single bytes from an SQLBlob.
* Use stack buffer for raw key pragma.
* Validate pragma keys against an allow-list.
* Defensively optimistically release SharedCloseables.
* Fix single SQLBlob.read return value.
* Fix traceV2 case fall-through in sqlite3_jni.cpp.

## Version 0.29.8

### Fixes

* Optimistically retain SharedCloseable.
* Replace a use of update holder.
* Validate savepoint names.

### Dependencies

* OpenSSL 3.5.6

## Version 0.29.7

### Fixes

* Install missing library for native publication workflow.

## Version 0.29.6

### Fixes

* Statically link libstdc++ and libgcc into the Linux native library.

## Version 0.29.5

### Fixes

* Separate code properties in SelektSQLException.

## Version 0.29.4

### Fixes

* Define Gradle daemon JVM toolchain as Java 17.

### Features

* Provide bindings for SQLite3 interrupt.

### Dependencies

* Dokka 2.2.0
* Gradle 9.4.1
* Kotlin 2.3.20

## Version 0.29.3

### Dependencies

* SQLCipher 4.14.0

## Version 0.29.2

### Fixes

* Complete JdbcParameterMetaData's implementation.

### Dependencies

* Kotlin 2.3.10

## Version 0.29.1

### Fixes

* Support JDBC generated keys.

## Version 0.29.0

### Fixes

* Rollback quietly when ending a transaction in case SQLite3 rolled back on conflict.

### Features

* Support savepoints.

### Dependencies

* Gradle 9.4.0

## Version 0.28.1

### Fixes

* Offer Selekt JDBC Driver among services.

## Version 0.28.0

### Features

* Experimental JDBC facade.

## Version 0.27.2

### Fixes

* Explicitly set the POM description of each subproject.

## Version 0.27.1

### Fixes

* Consistently set the description property on each subproject.

## Version 0.27.0

### Features

* Use Foreign Function and Memory APIs with Java 25.

### Dependencies

* Android Gradle Plugin 8.12.1

## Version 0.26.4

### Dependencies

* Android Gradle Plugin 8.13.2
* Gradle 9.3.1
* OpenSSL 3.5.5
* SQLCipher 4.13.0

## Version 0.26.3

### Fixes

* Inline `updateHolder` in sqlite3_jni.
* Further reduce what we build for SSL (unused).
* Provide rollback to savepoint support.
* Fix stray :OpenSSL build directory.

### Dependencies

* Gradle 9.3.0.
* Kotlin 2.3.0.
* KSP 2.3.4.

## Version 0.26.2

### Fixes

* Statically link mimalloc for builds targeting the JVM.

## Version 0.26.1

### Fixes

* Add darwin-aarch64 to the list of published native JARs.

## Version 0.26.0

### Fixes

* Publish Linux and MacOS native builds.

## Version 0.25.3

### Fixes

* Consistent use of variant `out Any?` instead of the `*` wildcard for Arrays.
* Offer Java-friendly Iterable and Stream alternatives for batch method.
* Add the dependency on selekt-android-sqlcipher to Android benchmark.

### Dependencies

* Licensee plugin 1.14.1.

## Version 0.25.2

### Fixes

* Replace .remove with .poll in Mutex.

### Dependencies

* Gradle 8.14.3.
* NDK 27d (27.3.13750724).
* Nexus Publish Plugin 2.0.0.

## Version 0.25.1

### Fixes

* Add selekt-sqlite3-native to the BOM.
* Portable Selekt native build for Linux.

## Version 0.25.0

### Features

* Selekt for Linux.

### Dependencies

* Gradle 8.14.

## Version 0.24.0

### Fixes

* Publish to the subgroup com.bloomberg.selekt on Maven Central.

## Version 0.23.3

### Dependencies

* Gradle 8.13.

## Version 0.23.2

### Dependencies

* Android Gradle Plugin 8.7.3.
* Gradle 8.12.

## Version 0.23.1

### Dependencies

* Android Gradle Plugin 8.6.1.
* Gradle 8.10.2.

## Version 0.23.0

### Fixes

* Replace use of `ScheduledExecutorService.scheduleAtFixedRate` with `ScheduledExecutorService.scheduleWithFixedDelay` when evicting from the connection pools. `ScheduledExecutorService.scheduleAtFixedRate` is an API discouraged by Android Lint.
* Support compiling 16 KB-aligned shared libraries with Android NDK version r27 and higher.

## Version 0.22.3

### Dependencies

* Kotlin 2.0.20.

## Version 0.22.2

### Dependencies

* Android Gradle Plugin 8.5.2.
* Gradle 8.10.
* Kotlin 1.9.24.
* NDK 27.

## Version 0.22.1

### Dependencies

* Android Gradle Plugin 8.3.2.
* Gradle 8.7.

## Version 0.22.0

Warning: This release decouples the choice of SQLite implementation from the main Android artifact, and requires an additional dependency declaration. Please refer to the [getting started](https://bloomberg.github.io/selekt/getting_started/#integration) guide.

### Fixes

* Use Kotlin's `Enum.entries` instead of `Enum.values()`.
* Decouple the choice of SQLite implementation from the main Android artifact.
* Publish a BOM.

### Dependencies

* Android SDK 34.
* Dokka 1.9.10.
* Gradle 8.6.
* Junit 5.10.1.
* Kotlin 1.9.22.
* Kotlin Coroutines 1.7.3.
* Mockito 5.10.0.
* Mockito-Kotlin 5.2.1.
* NDK 26.1.
* Room 2.6.1.

## Version 0.21.0

Warning: This release migrates from OpenSSL 1.1.1v to OpenSSL 3.1.2.

### Dependencies

* Kotlin 1.9.10.
* OpenSSL 3.1.2.

## Version 0.20.0

### Features

* Enable Gradle configuration cache.

### Dependencies

* Android Gradle Plugin 8.0.2.
* Gradle 8.3.
* Kotlin 1.9.0.
* OpenSSL 1.1.1v.
* SQLCipher 4.5.5.

## Version 0.19.0

### Dependencies

* Android Benchmark 1.2.0-alpha13.
* Android Gradle Plugin 8.0.1.
* Gradle 8.1.1.
* Java 17.
* Kotlin 1.8.21.
* SQLCipher 4.5.4.

## Version 0.18.2

### Dependencies

* Room 2.5.1.

## Version 0.18.1

### Dependencies

* Android Benchmark Gradle Plugin 1.1.1.
* Android Gradle Plugin 7.4.2.
* Dokka 1.8.10.
* Gradle 7.6.1.
* JUnit 5.9.2.
* Kotlin 1.8.20.
* Mockito 5.3.0.
* NDK 25.2.9519653.

## Version 0.18.0

### Dependencies

* OpenSSL 1.1.1t.

## Version 0.17.1

### Dependencies

* Android Gradle Plugin 7.4.1.
* Kotlin 1.8.10.

## Version 0.17.0

### Dependencies

* Android Build Tools 33.0.1.
* Android Gradle Plugin 7.3.1.
* Gradle 7.6.
* Kotlin 1.8.0.
* OpenSSL 1.1.1s.
* SQLCipher 4.5.3.

## Version 0.16.4

### Dependencies

* Android Gradle Plugin 7.2.2.
* Android SDK 33.
* CMake 3.22.1.
* Kotlin 1.7.10.
* Kotlin Coroutines 1.6.4.
* NDK 25.1.8937393.

## Version 0.16.3

### Dependencies

* Build Tools 33.0.0.
* Gradle 7.5.1.
* LiveData 2.5.0.
* NDK 25.0.8775105.
* OpenSSL 1.1.1q.
* SQLCipher 4.5.2.

## Version 0.16.2

### Fixes

* Use Junit5 for all tests including Android.

### Dependencies

* Android Benchmark Gradle Plugin 1.1.0.
* Android Gradle Plugin 7.2.1.
* Android SDK 32.
* Kotlin Coroutines 1.6.2.
* OpenSSL 1.1.1p.

## Version 0.16.1

### Fixes

* Friendlier Java APIs.
* Prefer `Files.createTempFile` when unpacking native libraries from the JAR in the JVM.

### Dependencies

* LiveData 2.4.1.
* Mockito 4.6.1.
* NDK 24.0.8215888.
* Robolectric 4.8.1.
* Room 2.4.2.

## Version 0.16.0

### Dependencies

* Android Gradle Plugin 7.2.0.
* OpenSSL 1.1.1o.

## Version 0.15.7

### Dependencies

* Detekt 1.20.0.
* Kotlin 1.6.21.
* Kotlin Coroutines 1.6.1.
* Ktlint 0.45.2
* Ktlint Gradle plugin 10.3.0.

## Version 0.15.6

### Dependencies

* Gradle 7.4.2.
* Kotlin 1.6.20.

## Version 0.15.5

### Fixes

* Correct our SQLCipher version property to read "4.5.1".

### Dependencies

* OpenSSL 1.1.1n.

## Version 0.15.4

### Dependencies

* Android Build Tools 32.0.0.
* Android Gradle Plugin 7.1.2.
* Gradle 7.4.1.
* Kotlin Coroutines 1.6.0
* Kover 0.5.0.
* Ktlint 0.44.0.
* SQLCipher 4.5.1.

## Version 0.15.3

### Dependencies

* AssertJ 3.22.0.
* Detekt 1.19.0.
* Dokka 1.6.10.
* Gradle 7.3.3.
* JMH 1.34.
* Ktlint 0.43.2.
* Ktlint Gradle plugin 10.2.1.
* Mockito 4.0.0.
* Robolectric 4.7.3.

## Version 0.15.2

### Dependencies

* Dokka 1.6.0.
* Gradle 7.3.2.
* Kotlin 1.6.10.
* NDK 23.1.7779620.
* OpenSSL 1.1.1m.
* Robolectric 4.7.2.

## Version 0.15.1

### Fixes

* Correct SQLCipher version name for publication.

### Dependencies

* Gradle 7.3.1.

## Version 0.15.0

### Dependencies

* Gradle 7.3.
* Kotlin 1.6.0.
* SQLCipher 4.5.0.

## Version 0.14.5

### Fixes

* Remove extraneous prepared statement reset when retrying for busy.

## Version 0.14.4

### Fixes

* Further reduce OpenSSL binary size with the no-filenames configuration option.

### Dependencies

* OpenSSL 1.1.1l.
* Kotlin 1.5.31.

## Version 0.14.3

### Fixes

* Move Experimental annotation into the dedicated annotations package, alongside the rest.

### Optimisations

* Reset and clear bindings for prepared statements in one JNI hop instead of two.

### Dependencies

* Android SDK 31.
* Kotlin Coroutines 1.5.1.

## Version 0.14.2

### Features

* Make `SQLiteDatabase.beginTransaction` et al public API but carrying a health warning.

### Optimisations

* Further reductions in the OpenSSL libcrypto.a binary size.

### Dependencies

* Android Gradle Plugin 7.0.2.
* Android Lint 30.0.2.
* Kotlin 1.5.30.

## Version 0.14.1

### Features

* Reduced OpenSSL binary size.
* Publish Android benchmarks.
* Publish JMH benchmarks.
* Publish JVM integration tests.

### Dependencies

* Gradle 7.2.

## Version 0.14.0

### Fixes

* Remove all calls to `jcenter()` from our Gradle build scripts.

### Dependencies

* Android Gradle Plugin 7.0.0.
* Android Lint 30.0.0.
* Build Tools 31.0.0.
* Detekt 1.18.0.
* NDK LTS 23.0.
* OpenSSL 1.1.1k.
* Robolectric 4.6.1.

## Version 0.13.7

### Fixes

* Fix `SQLiteDatabase.yieldTransaction` so that the connection is temporarily returned to the pool even if the transaction is nested.
* Annotate `SQLiteDatabase.yieldTransaction` as throwing an `InterruptedException`, from the internal call to `Thread.sleep`.
* Forward the database reference to the received transaction block.

## Version 0.13.6

### Fixes

* Move the verification of the key size out of the JVM and closer to the native SQLite implementation. This makes it easier to swap out SQLite implementations.
* Introduce a Key convention, resolving the keying strategy outside of the JVM to make it easier to swap out SQLite implementations.
* The published Android sources jar is no longer empty.
* Publish a KDoc jar for the main Android subproject.

### Dependencies

* Dokka 1.5.0.
* Kotlin 1.5.21.

## Version 0.13.5

### Fixes

* Move SQLCipher for Android to its own Gradle subproject. This decouples Selekt from SQLCipher making it possible for other SQLite implementations to be swapped in.

## Version 0.13.4

### Fixes

* Close the `SingleObjectPool` factory under the pool's lock to make clear locally that all races with creating the connection while closing the pool really are avoided. The pool being closed means the database has been closed too and the sole connection should be idle. Any waiters trying to acquire this connection post-close will raise an exception, meaning there's no contention for the pool lock and no added delay clearing the key.

### Dependencies

* Android Gradle Plugin 4.2.2.
* Android NDK 21.4.7075529.
* Gradle 7.1.1.
* Licensee 1.1.0.
* Nexus Sonatype Gradle Plugin 1.1.0.

## Version 0.13.3

### Fixes

* Throw an `IllegalArgumentException` instead of an `IllegalStateException` when failing to add or remove a database from the registry.

### Dependencies

* Kotlin 1.5.20.
* Gradle 7.1.

## Version 0.13.2

### Optimisations

* Optimise trimming an SQL statement string just before resolving for its statement type.

## Version 0.13.1

### Fixes

* Attempt to destroy all idle connections in an eviction pass before ever throwing.

## Version 0.13.0

### Fixes

* Throw if we try to make a connection when the connection factory is closed.
* Scheduled eviction from the connection pool respects any cancellation of the eviction future.
* In `Mutex` only ever test the remaining available waiting time if the specified wait interval was non-negative to begin with.
* In `CommonObjectPool` decrement the internal connection count if making a connection should result in a thrown exception.
* In `CommonObjectPool` increment the internal connection count and then attempt to schedule for eviction, rather than the other way round.

### Features

* Support Java 11.

### Dependencies

* Android Gradle Plugin 4.2.1.
* Gradle 7.0.2.
* JaCoCo 0.8.7.
* Mockito 3.9.0.
* Mockito-Kotlin 3.2.0.

## Version 0.12.7

### Fixes

* Move the creation of the database connection keying SQL-statement string from the JVM into the JNI.

### Dependencies

* Android Gradle plugin 4.2.0.
* CMake 3.18.1.

## Version 0.12.6

### Fixes

* Fix convenience method for deleting database files, and extend its test coverage.
* Use the `ColumnType`-enum directly when converting to an Android Cursor column type. This increases code coverage by removing a branch we cannot test.
* Appeal instead to a Java-cast in Queries when casting an array, Kotlin's `as` results in a generated null-check branch which won't be encountered here and can't be tested. This increases code coverage.
* Reduce the number of logical branches in the pool implementations, simplifying these implementations and increasing their test coverage.

## Version 0.12.5

### Fixes

* Remove a redundant null-check around an atomic updater from `SharedCloseable`.
* Remove unused factory methods for activating, passivating and validating objects. Connections are encapsulated and entirely managed within a closed system.

### Optimisations

* Directly compare with the head of the waiter queue's address when deciding if the current thread is the next waiting thread, rather than via `Thread.equals`.

### Dependencies

* Gradle 7.0.
* Android Gradle Plugin 4.1.3.

## Version 0.12.4

### Fixes

* Add OpenSSL 1.1.1 dual license to the published Android artifact's pom.
* Provide Room example in integration instructions.
* Rename ci management element in pom.

## Version 0.12.3

### Fixes

* Add Zetetic LLC license to the published Android artifact's pom as well.

## Version 0.12.2

### Fixes

* Correct the common group co-ordinate for Selekt's remote dependencies.

## Version 0.12.1

Initial publication.
