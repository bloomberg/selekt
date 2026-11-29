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

function(selekt_configure_sqlite_mmap target)
  if(CMAKE_SIZEOF_VOID_P EQUAL 8)
    # Permit explicit large mappings on 64-bit builds; SQLite's default remains zero.
    math(EXPR mmap_limit_bytes "64 * 1024 * 1024 * 1024")
    target_compile_definitions(${target} PRIVATE SQLITE_MAX_MMAP_SIZE=${mmap_limit_bytes}LL)
  endif()
endfunction()
