# Native mmap limit regression

This standalone test compiles the generated SQLite amalgamation with Selekt's
production mmap CMake configuration. It uses SQLite's default VFS on Linux,
macOS or Windows. CI builds and runs both 32-bit and 64-bit Linux executables;
local macOS runs exercise the host pointer width.

Each test name includes its pointer width and `INT64_MAX`. Successful output
explicitly reports how `PRAGMA mmap_size=9223372036854775807` (JVM `Long.MAX_VALUE`)
is capped on that build. CI prints this output for both pointer widths.

The expected configured limits are intentional:

| Pointer width | Maximum requested mapping size |
| --- | --- |
| 32-bit | 2,147,418,112 bytes (`0x7fff0000`), SQLite's compiled default on these platforms |
| 64-bit | 68,719,476,736 bytes (64 GiB), Selekt's explicit compile-time override |

`PRAGMA mmap_size` reports the configured upper bound. It does not reserve that
much address space or promise that the OS can map that many bytes. The actual
mapping also depends on file size, address-space availability and VFS behavior.
The regression checks request clamping and successful database reads, without
creating multi-gigabyte files or mappings. These exact assertions do not apply to
custom VFS implementations, altered SQLite runtime limits or unsupported OSes.

The expected limits are independent of the value returned by the PRAGMA, so an
accidental change to the 32-bit fallback or 64-bit override fails the test. The
production ceiling is defined in `SQLite3/cmake/SQLiteMmap.cmake`; the native C
expectations deliberately repeat the policy as an independent regression check.
The JVM pool and JDBC tests instead read `MAX_MMAP_SIZE` from the loaded SQLite
library's compile options, so custom native builds do not inherit assumptions
from the JVM pointer width. The 8/50 GiB values are requested-size test inputs,
not additional native limits.

The default request remains zero. The test disables the codec to avoid OpenSSL and
JNI dependencies; encrypted-page behavior is covered separately by JDBC tests.
