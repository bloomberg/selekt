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

package com.bloomberg.selekt.jdbc.framework

import java.lang.reflect.Modifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class BackendIntegrationTest {
    @Test
    fun selektUsesTheBackendForTheSelectedRuntime() {
        val open = Class.forName("com.bloomberg.selekt.ExternalSQLite")
            .getDeclaredMethod("openV2", String::class.java, Int::class.javaPrimitiveType, LongArray::class.java)
        assertEquals(Runtime.version().feature() >= 25, !Modifier.isNative(open.modifiers))
    }
}
