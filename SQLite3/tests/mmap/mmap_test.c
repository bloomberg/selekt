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

#include "sqlite3.h"

#include <inttypes.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#define GIB_BYTES (INT64_C(1024) * 1024 * 1024)

static int check_pragma(sqlite3 *database, const char *sql, sqlite3_int64 expected) {
    sqlite3_stmt *statement = NULL;
    int result = sqlite3_prepare_v2(database, sql, -1, &statement, NULL);
    if (result != SQLITE_OK) {
        fprintf(stderr, "%s: prepare failed (%d): %s\n", sql, result, sqlite3_errmsg(database));
        return 0;
    }
    result = sqlite3_step(statement);
    int success = 0;
    if (result != SQLITE_ROW) {
        fprintf(stderr, "%s: first step expected SQLITE_ROW, got %d: %s\n", sql, result, sqlite3_errmsg(database));
    } else if (sqlite3_column_type(statement, 0) != SQLITE_INTEGER) {
        fprintf(stderr, "%s: expected SQLITE_INTEGER, got type %d\n", sql, sqlite3_column_type(statement, 0));
    } else {
        const sqlite3_int64 actual = sqlite3_column_int64(statement, 0);
        if (actual != expected) {
            fprintf(stderr, "%s: expected %" PRId64 ", got %" PRId64 "\n", sql, (int64_t)expected, (int64_t)actual);
        } else {
            result = sqlite3_step(statement);
            success = result == SQLITE_DONE;
            if (!success) {
                fprintf(stderr, "%s: completion expected SQLITE_DONE, got %d: %s\n",
                    sql, result, sqlite3_errmsg(database));
            }
        }
    }
    result = sqlite3_finalize(statement);
    if (result != SQLITE_OK) {
        fprintf(stderr, "%s: finalize failed (%d): %s\n", sql, result, sqlite3_errmsg(database));
        success = 0;
    }
    return success;
}

static int check_request(sqlite3 *database, sqlite3_int64 requested, sqlite3_int64 maximum) {
    char sql[80];
    sqlite3_int64 expected = requested < maximum ? requested : maximum;
    snprintf(sql, sizeof(sql), "PRAGMA mmap_size=%" PRId64, (int64_t)requested);
    const int success = check_pragma(database, sql, expected)
        && check_pragma(database, "PRAGMA mmap_size", expected)
        && check_pragma(database, "SELECT value FROM items", 42);
    if (success && requested == INT64_MAX) {
        printf("%zu-bit PRAGMA mmap_size=INT64_MAX (JVM Long.MAX_VALUE=%" PRId64 ") capped to %" PRId64 " bytes\n",
            sizeof(void *) * 8, (int64_t)requested, (int64_t)expected);
    }
    return success;
}

int main(int argc, char **argv) {
    const char *bits = sizeof(void *) == 4 ? "32" : "64";
    if (argc != 2 || strcmp(argv[1], bits) != 0 || sizeof(sqlite3_int64) != 8) {
        fprintf(stderr, "Expected pointer width does not match actual %zu-bit build\n", sizeof(void *) * 8);
        return 1;
    }
    const char *path = "mmap-test.db";
    /* With the default Linux/macOS/Windows VFS, SQLite caps 32-bit builds at
     * SQLITE_MAX_MMAP_SIZE=0x7fff0000; Selekt overrides this to 64 GiB only on
     * 64-bit builds. PRAGMA mmap_size reports this configured upper bound,
     * not a reservation or the number of bytes the OS can actually map.
     * See README.md for the deliberately platform-specific test contract. */
    const sqlite3_int64 maximum = sizeof(void *) == 4 ? INT64_C(0x7fff0000) : 64 * GIB_BYTES;
    const sqlite3_int64 requests[] = {
        0, INT64_C(1048576), 8 * GIB_BYTES, 50 * GIB_BYTES, INT64_MAX, 0
    };
    sqlite3 *database = NULL;
    remove(path);
    const int open_result = sqlite3_open(path, &database);
    int success = open_result == SQLITE_OK;
    if (!success) {
        fprintf(stderr, "%s: open failed (%d): %s\n", path, open_result,
            database != NULL ? sqlite3_errmsg(database) : sqlite3_errstr(open_result));
    }
    if (success) {
        success = sqlite3_exec(database, "CREATE TABLE items(value INTEGER); INSERT INTO items VALUES(42)",
            NULL, NULL, NULL) == SQLITE_OK;
    }
    if (success) {
        success = check_pragma(database, "PRAGMA mmap_size", 0);
    }
    if (success) {
        for (size_t index = 0; index < sizeof(requests) / sizeof(requests[0]); ++index) {
            if (!check_request(database, requests[index], maximum)) {
                success = 0;
                break;
            }
        }
    }
    if (!success && open_result == SQLITE_OK) {
        fprintf(stderr, "Native mmap regression failed: %s\n", sqlite3_errmsg(database));
    }
    /* A failed sqlite3_open() can still allocate a handle that must be closed. */
    if (database != NULL) {
        const int close_result = sqlite3_close(database);
        if (close_result != SQLITE_OK) {
            fprintf(stderr, "%s: close failed (%d): %s\n", path, close_result, sqlite3_errstr(close_result));
            success = 0;
        }
    }
    remove(path);
    if (success) {
        printf("%s-bit mmap requests cap at %" PRId64 " bytes; default remains zero\n", bits, (int64_t)maximum);
    }
    return success ? 0 : 1;
}
