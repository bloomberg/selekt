# Copyright 2026 Bloomberg Finance L.P.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

cmake_minimum_required(VERSION 3.22)
project(SelektMmapTest LANGUAGES C)

if(NOT CMAKE_SYSTEM_NAME MATCHES "^(Linux|Darwin|Windows)$")
  message(FATAL_ERROR "The mmap-limit regression expects SQLite's Linux, macOS or Windows default VFS")
endif()

enable_testing()
include(../../cmake/SQLiteMmap.cmake)

# Exercise the generated SQLite implementation and production mmap setting without
# JNI or OpenSSL. SQLCipher disables mmap for encrypted pages; this tests unkeyed I/O.
add_executable(selekt_mmap_test
  mmap_test.c
  ../../sqlite3/generated/cpp/sqlite3.c
)
set_target_properties(selekt_mmap_test PROPERTIES C_STANDARD 99 C_STANDARD_REQUIRED ON)
target_include_directories(selekt_mmap_test PRIVATE ../../sqlite3/generated/include/sqlite3)
# SQLCipher 5 includes its codec by default; this unkeyed test must explicitly omit it.
target_compile_definitions(selekt_mmap_test PRIVATE
  OMIT_SQLCIPHER
  SQLITE_THREADSAFE=0
  SQLITE_OMIT_LOAD_EXTENSION
)
selekt_configure_sqlite_mmap(selekt_mmap_test)

set(SELEKT_EXPECTED_POINTER_BITS "" CACHE STRING "Required pointer width for the native regression")
if(NOT SELEKT_EXPECTED_POINTER_BITS MATCHES "^(32|64)$")
  message(FATAL_ERROR "Set SELEKT_EXPECTED_POINTER_BITS to 32 or 64")
endif()
set(mmap_test_name mmap_limits_${SELEKT_EXPECTED_POINTER_BITS}bit_including_INT64_MAX)
add_test(NAME ${mmap_test_name} COMMAND selekt_mmap_test ${SELEKT_EXPECTED_POINTER_BITS})
set_tests_properties(${mmap_test_name} PROPERTIES TIMEOUT 30)
