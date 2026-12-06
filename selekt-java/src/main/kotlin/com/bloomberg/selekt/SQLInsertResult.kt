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

/**
 * Results captured from the executing connection immediately after an INSERT.
 *
 * @property changedRowCount Number of rows directly changed, or -1 if execution did not complete.
 * @property lastInsertedRowId SQLite's last inserted row ID, or -1 if no rows changed or execution did not complete.
 */
data class SQLInsertResult(val changedRowCount: Int, val lastInsertedRowId: Long)
