/*
 * Copyright 2020 Bloomberg Finance L.P.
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

#include <jni.h>
#include <sqlite3/sqlite3.h>
#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__x86_64__) || defined(_M_X64)
#include <emmintrin.h>
#endif
#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <limits>
#include <memory>
#include <new>
#include <stdexcept>
#include <bloomberg/AutoJByteArray.h>
#include <bloomberg/log.h>
#include <SelektConfig.h>
#include <unordered_map>
#include <vector>
#include <mutex>

#ifdef VEC1_STATIC
extern "C" int sqlite3_vec1_extra_init(const char* z);
#endif

namespace {
    constexpr jsize DIRECT_ASCII_BIND_MAX_LENGTH = 256;
    constexpr jsize BLOB_BIND_STACK_CAPACITY = 2048;
    constexpr jsize TEXT_BIND_STACK_CAPACITY = 512;
    // Apple Silicon JMH results show that direct widening wins through 64 bytes,
    // while HotSpot's UTF-8 decoder is faster above it. Keep x86-64 equally
    // bounded until its platform-specific crossover is measured. See benchmarks_jdbc.md.
    constexpr jsize DIRECT_ASCII_COLUMN_MAX_LENGTH = 64;
    // The packed JNI buffer starts with one length/status byte per column, followed by ASCII payloads.
    // Limiting each call to 16 columns keeps pointer metadata on the stack and bounds the critical section.
    constexpr jsize MAX_PACKED_TEXT_COLUMNS = 16;
    constexpr unsigned char PACKED_TEXT_NULL = 0xff;
    constexpr unsigned char PACKED_TEXT_EXACT = 0xfe;
    constexpr unsigned char PACKED_TEXT_DEFERRED = 0xfd;
    constexpr std::int32_t RAW_KEY_SIZE = 32;
    constexpr auto INVALID_SECRET_POINTER_MESSAGE =
        "Secret pointer must reference a live allocation whose size matches the key length.";

    struct SecretAllocationHeader {
        std::uint32_t magic;
        std::uint32_t size;
        std::uint32_t sizeComplement;
    };

    constexpr std::uint32_t SECRET_ALLOCATION_MAGIC = 0x534c4b54; // "SLKT"

    // Secret pointers may cross connection and thread boundaries. Every registry access must hold this mutex.
    struct SecretAllocationRegistry {
        std::mutex mutex;
        std::unordered_map<const unsigned char*, std::uint32_t> allocations;
    };

    SecretAllocationRegistry& secretAllocationRegistry() {
        static SecretAllocationRegistry registry;
        return registry;
    }

#if defined(__aarch64__)
    bool tryWidenAscii(const unsigned char* source, jchar* destination, int length) noexcept {
        static_assert(sizeof(jchar) == sizeof(uint16_t));
        int index = 0;
        auto const highBit = vdupq_n_u8(0x80);
        auto const vectorizedLength = length & ~15;
        for (; index < vectorizedLength; index += 16) {
            auto const bytes = vld1q_u8(source + index);
            if (vmaxvq_u8(vandq_u8(bytes, highBit)) != 0) {
                return false;
            }
            vst1q_u16(destination + index, vmovl_u8(vget_low_u8(bytes)));
            vst1q_u16(destination + index + 8, vmovl_u8(vget_high_u8(bytes)));
        }
        for (; index < length; ++index) {
            if (source[index] > 0x7f) {
                return false;
            }
            destination[index] = source[index];
        }
        return true;
    }
#elif defined(__x86_64__) || defined(_M_X64)
    bool tryWidenAscii(const unsigned char* source, jchar* destination, int length) noexcept {
        static_assert(sizeof(jchar) == sizeof(uint16_t));
        int index = 0;
        auto const zero = _mm_setzero_si128();
        auto const vectorizedLength = length & ~15;
        for (; index < vectorizedLength; index += 16) {
            __m128i bytes;
            std::memcpy(&bytes, source + index, sizeof(bytes));
            if (_mm_movemask_epi8(bytes) != 0) {
                return false;
            }
            auto const lower = _mm_unpacklo_epi8(bytes, zero);
            auto const upper = _mm_unpackhi_epi8(bytes, zero);
            std::memcpy(destination + index, &lower, sizeof(lower));
            std::memcpy(destination + index + 8, &upper, sizeof(upper));
        }
        for (; index < length; ++index) {
            if (source[index] > 0x7f) {
                return false;
            }
            destination[index] = source[index];
        }
        return true;
    }
#endif

    bool tryCopyAscii(const unsigned char* source, unsigned char* destination, int length) noexcept {
        int index = 0;
#if defined(__aarch64__)
        auto const highBit = vdupq_n_u8(0x80);
        auto const vectorizedLength = length & ~15;
        for (; index < vectorizedLength; index += 16) {
            auto const bytes = vld1q_u8(source + index);
            if (vmaxvq_u8(vandq_u8(bytes, highBit)) != 0) {
                return false;
            }
            vst1q_u8(destination + index, bytes);
        }
#elif defined(__x86_64__) || defined(_M_X64)
        auto const vectorizedLength = length & ~15;
        for (; index < vectorizedLength; index += 16) {
            __m128i bytes;
            std::memcpy(&bytes, source + index, sizeof(bytes));
            if (_mm_movemask_epi8(bytes) != 0) {
                return false;
            }
            std::memcpy(destination + index, &bytes, sizeof(bytes));
        }
#endif
        for (; index < length; ++index) {
            if (source[index] > 0x7f) {
                return false;
            }
            destination[index] = source[index];
        }
        return true;
    }

    void* pointerFromJLong(jlong value) noexcept {
        auto const address = static_cast<std::uintptr_t>(value);
        static_assert(sizeof(address) == sizeof(void*));
        void* pointer = nullptr;
        std::memcpy(&pointer, &address, sizeof(pointer));
        return pointer;
    }

    struct ThrowableClasses {
        jclass illegalArgumentException = nullptr;
        jclass illegalStateException = nullptr;
        jclass indexOutOfBoundsException = nullptr;
        jclass outOfMemoryError = nullptr;
    };

    ThrowableClasses& throwableClasses() {
        static ThrowableClasses instance;
        return instance;
    }

#ifdef VEC1_STATIC
    std::once_flag vec1AutoExtensionOnce;
    int vec1AutoExtensionResult = SQLITE_OK;
#endif
}

bool initThrowableClasses(JNIEnv* env) {
    auto& classes = throwableClasses();
    auto findAndCache = [&](const char* name) -> jclass {
        auto local = env->FindClass(name);
        if (local == nullptr) {
            return nullptr;
        }
        auto global = (jclass)env->NewGlobalRef(local);
        env->DeleteLocalRef(local);
        return global;
    };
    classes.illegalArgumentException = findAndCache("java/lang/IllegalArgumentException");
    classes.illegalStateException = findAndCache("java/lang/IllegalStateException");
    classes.indexOutOfBoundsException = findAndCache("java/lang/IndexOutOfBoundsException");
    classes.outOfMemoryError = findAndCache("java/lang/OutOfMemoryError");
    if (classes.illegalArgumentException != nullptr
        && classes.illegalStateException != nullptr
        && classes.indexOutOfBoundsException != nullptr
        && classes.outOfMemoryError != nullptr) {
        return true;
    }
    auto cleanup = [&](jclass& ref) {
        if (ref != nullptr) {
            env->DeleteGlobalRef(ref);
            ref = nullptr;
        }
    };
    cleanup(classes.illegalArgumentException);
    cleanup(classes.illegalStateException);
    cleanup(classes.indexOutOfBoundsException);
    cleanup(classes.outOfMemoryError);
    return false;
}

void throwIllegalArgumentException(JNIEnv* env, const char* message) {
    auto cls = throwableClasses().illegalArgumentException;
    if (cls != nullptr) {
        env->ThrowNew(cls, message);
    }
}

void throwIllegalStateException(JNIEnv* env, const char* message) {
    auto cls = throwableClasses().illegalStateException;
    if (cls != nullptr) {
        env->ThrowNew(cls, message);
    }
}

void throwIndexOutOfBoundsException(JNIEnv* env, const char* message) {
    auto cls = throwableClasses().indexOutOfBoundsException;
    if (cls != nullptr) {
        env->ThrowNew(cls, message);
    }
}

void throwOutOfMemoryError(JNIEnv* env, const char* message) {
    auto cls = throwableClasses().outOfMemoryError;
    if (cls != nullptr) {
        env->ThrowNew(cls, message);
    }
}

using NativeCString = std::unique_ptr<char, decltype(&sqlite3_free)>;

NativeCString getNativeCString(JNIEnv* env, jstring value) {
    const auto release = [env, value](const jchar* characters) {
        env->ReleaseStringChars(value, characters);
    };
    std::unique_ptr<const jchar, decltype(release)> characters(env->GetStringChars(value, nullptr), release);
    if (characters == nullptr) {
        if (!env->ExceptionCheck()) {
            throwOutOfMemoryError(env, "GetStringChars");
        }
        return {nullptr, sqlite3_free};
    }

    auto const length = env->GetStringLength(value);
    // Three bytes per UTF-16 code unit also bounds supplementary characters,
    // whose surrogate pairs use four bytes in standard UTF-8 (six in JNI UTF-8).
    auto const capacity = 3 * static_cast<sqlite3_uint64>(length) + 1;
    NativeCString bytes(static_cast<char*>(sqlite3_malloc64(capacity)), sqlite3_free);
    if (bytes == nullptr) {
        throwOutOfMemoryError(env, "sqlite3_malloc64");
        return bytes;
    }
    auto* destination = bytes.get();
    for (jsize index = 0; index < length; ++index) {
        auto character = static_cast<std::uint32_t>(characters.get()[index]);
        if (character == 0) {
            throwIllegalArgumentException(env, "Native C strings must not contain NUL.");
            return {nullptr, sqlite3_free};
        }
        if (character >= 0xd800 && character <= 0xdfff) {
            if (character <= 0xdbff && index + 1 < length
                && characters.get()[index + 1] >= 0xdc00 && characters.get()[index + 1] <= 0xdfff) {
                character = 0x10000 + ((character - 0xd800) << 10) + (characters.get()[++index] - 0xdc00);
            } else {
                // Match String.toByteArray(UTF_8), including bindText's malformed-input convention.
                character = '?';
            }
        }
        if (character < 0x80) {
            *destination++ = static_cast<char>(character);
        } else if (character < 0x800) {
            *destination++ = static_cast<char>(0xc0 | (character >> 6));
            *destination++ = static_cast<char>(0x80 | (character & 0x3f));
        } else if (character < 0x10000) {
            *destination++ = static_cast<char>(0xe0 | (character >> 12));
            *destination++ = static_cast<char>(0x80 | ((character >> 6) & 0x3f));
            *destination++ = static_cast<char>(0x80 | (character & 0x3f));
        } else {
            *destination++ = static_cast<char>(0xf0 | (character >> 18));
            *destination++ = static_cast<char>(0x80 | ((character >> 12) & 0x3f));
            *destination++ = static_cast<char>(0x80 | ((character >> 6) & 0x3f));
            *destination++ = static_cast<char>(0x80 | (character & 0x3f));
        }
    }
    *destination = '\0';
    return bytes;
}

static inline bool updateHolder(JNIEnv* env, jlongArray array, int offset, jlong value) {
    env->SetLongArrayRegion(array, offset, 1, &value);
    return !env->ExceptionCheck();
}

static bool validateOutputHolder(JNIEnv* env, jarray holder, const char* message) {
    if (env->GetArrayLength(holder) < 1) {
        throwIndexOutOfBoundsException(env, message);
        return false;
    }
    return true;
}

static jbyteArray newByteArray(JNIEnv* env, const void* p, jsize size) {
    jbyteArray array = env->NewByteArray(size);
    if (array == nullptr) {
        throwOutOfMemoryError(env, "NewByteArray");
        return nullptr;
    } else if (size > 0) {
        void* buffer = env->GetPrimitiveArrayCritical(array, nullptr);
        if (buffer == nullptr) {
            throwOutOfMemoryError(env, "GetPrimitiveArrayCritical");
            return nullptr;
        }
        std::memcpy(buffer, p, static_cast<size_t>(size));
        env->ReleasePrimitiveArrayCritical(array, buffer, 0);
    }
    return array;
}

static int rawKeyImpl(sqlite3* db, const void* key, int keyLength) {
    char sql[81];
    std::memcpy(sql, "PRAGMA key=\"x'", 14);
    const char hex_chars[] = "0123456789abcdef";
    auto* bytes = reinterpret_cast<const unsigned char*>(key);
    for (int i = 0; i < keyLength; ++i) {
        auto byte = static_cast<std::byte>(bytes[i]);
        sql[14 + 2*i] = hex_chars[std::to_integer<unsigned char>(byte >> 4)];
        sql[15 + 2*i] = hex_chars[std::to_integer<unsigned char>(byte & std::byte{0xF})];
    }
    sql[78] = '\'';
    sql[79] = '"';
    sql[80] = '\0';
    auto result = sqlite3_exec(db, sql, nullptr, nullptr, nullptr);
    selekt::secure_zero(reinterpret_cast<unsigned char*>(sql), sizeof(sql));
    return result;
}

template <typename Operation>
static int withRegisteredSecret(
    const unsigned char* pointer,
    std::int32_t length,
    Operation operation
) {
    if (pointer == nullptr || length != RAW_KEY_SIZE) {
        return SQLITE_MISMATCH;
    }
    struct SensitiveSnapshot {
        std::array<unsigned char, RAW_KEY_SIZE> bytes{};

        ~SensitiveSnapshot() {
            selekt::secure_zero(bytes.data(), bytes.size());
        }
    };
    SensitiveSnapshot snapshot;
    {
        auto& registry = secretAllocationRegistry();
        std::scoped_lock lock(registry.mutex);
        auto const registered = registry.allocations.find(pointer);
        if (registered == registry.allocations.end()
            || registered->second != static_cast<std::uint32_t>(length)) {
            return SQLITE_MISMATCH;
        }
        // Keep freeSecret from invalidating the allocation while its contents are copied.
        std::memcpy(snapshot.bytes.data(), pointer, snapshot.bytes.size());
    }
    return operation(snapshot.bytes.data(), length);
}

static jint rawKey(
    JNIEnv* env,
    jlong jdb,
    jbyteArray jkey,
    jint keyLength
) {
    if (keyLength != 32) {
        throwIllegalArgumentException(env, "Key must be 32 bytes in size.");
        return SQLITE_ERROR;
    }
    if (env->GetArrayLength(jkey) != keyLength) {
        throwIllegalArgumentException(env, "Key array size must match the declared length.");
        return SQLITE_ERROR;
    }
    try {
        AutoJSensitiveByteArray key(env, jkey, keyLength);
        return rawKeyImpl(reinterpret_cast<sqlite3*>(jdb), key.data(), keyLength);
    } catch (const JniOutOfMemoryError&) {
        return SQLITE_NOMEM;
    } catch (const JniArrayLengthError&) {
        return SQLITE_ERROR;
    }
}

extern "C" void* selekt_secret_alloc(int32_t size) {
    if (size <= 0) {
        return nullptr;
    }
    auto const capacity = static_cast<std::uint32_t>(size);
    auto const allocationSize = sizeof(SecretAllocationHeader) + static_cast<std::size_t>(capacity);
    auto allocation = std::unique_ptr<unsigned char[]>{
        new (std::nothrow) unsigned char[allocationSize]()
    };
    if (allocation == nullptr) {
        return nullptr;
    }
    SecretAllocationHeader const header{
        SECRET_ALLOCATION_MAGIC,
        capacity,
        ~capacity
    };
    std::memcpy(allocation.get(), &header, sizeof(header));
    auto* secret = allocation.get() + sizeof(SecretAllocationHeader);
    try {
        auto& registry = secretAllocationRegistry();
        std::scoped_lock lock(registry.mutex);
        registry.allocations.emplace(secret, capacity);
    } catch (...) {
        // The C allocation contract reports registry allocation failure as nullptr; JNI and FFM translate it to OOME.
        selekt::secure_zero(allocation.get(), allocationSize);
        return nullptr;
    }
    allocation.release();
    return secret;
}

extern "C" int selekt_secret_free(void* p, int32_t size) {
    if (size <= 0) {
        return SQLITE_MISMATCH;
    }
    if (p == nullptr) {
        return SQLITE_OK;
    }
    unsigned char* allocation = nullptr;
    SecretAllocationHeader header{};
    {
        auto& registry = secretAllocationRegistry();
        std::scoped_lock lock(registry.mutex);
        auto const registered = registry.allocations.find(static_cast<const unsigned char*>(p));
        if (registered == registry.allocations.end()
            || registered->second != static_cast<std::uint32_t>(size)) {
            return SQLITE_MISMATCH;
        }
        // Establish pointer provenance before dereferencing the adjacent header supplied by the caller.
        allocation = static_cast<unsigned char*>(p) - sizeof(SecretAllocationHeader);
        std::memcpy(&header, allocation, sizeof(header));
        if (header.magic != SECRET_ALLOCATION_MAGIC
            || header.size == 0
            || header.size > static_cast<std::uint32_t>(std::numeric_limits<std::int32_t>::max())
            || header.sizeComplement != ~header.size
            || static_cast<std::uint32_t>(size) != header.size) {
            return SQLITE_MISMATCH;
        }
        registry.allocations.erase(registered);
    }
    auto owner = std::unique_ptr<unsigned char[]>{allocation};
    auto const allocationSize = sizeof(SecretAllocationHeader) + static_cast<std::size_t>(header.size);
    selekt::secure_zero(owner.get(), allocationSize);
    return SQLITE_OK;
}

extern "C" int selekt_secret_store(
    void* p,
    int32_t capacity,
    const void* source,
    int32_t length
) {
    if (p == nullptr
        || capacity <= 0
        || length < 0
        || length > capacity
        || (source == nullptr && length > 0)) {
        return SQLITE_MISMATCH;
    }
    auto& registry = secretAllocationRegistry();
    std::scoped_lock lock(registry.mutex);
    auto const registered = registry.allocations.find(static_cast<const unsigned char*>(p));
    if (registered == registry.allocations.end()
        || registered->second != static_cast<std::uint32_t>(capacity)) {
        return SQLITE_MISMATCH;
    }
    if (length > 0) {
        std::memcpy(p, source, static_cast<std::size_t>(length));
    }
    return SQLITE_OK;
}

extern "C" int selekt_secret_key(sqlite3* db, const unsigned char* key, int32_t length) {
    return withRegisteredSecret(
        key,
        length,
        [db](const unsigned char* snapshot, std::int32_t snapshotLength) {
            return rawKeyImpl(db, snapshot, snapshotLength);
        }
    );
}

extern "C" int selekt_raw_key(sqlite3* db, const unsigned char* key, int32_t length) {
    if (key == nullptr || length != RAW_KEY_SIZE) {
        return SQLITE_MISMATCH;
    }
    return rawKeyImpl(db, key, length);
}

extern "C" int selekt_secret_rekey(sqlite3* db, const unsigned char* key, int32_t length) {
    if (length == 0) {
        return sqlite3_rekey(db, nullptr, 0);
    }
    return withRegisteredSecret(
        key,
        length,
        [db](const unsigned char* snapshot, std::int32_t snapshotLength) {
            return sqlite3_rekey(db, snapshot, snapshotLength);
        }
    );
}

static jint registeredSecretResult(JNIEnv* env, int result) {
    if (result == SQLITE_MISMATCH) {
        throwIllegalArgumentException(env, INVALID_SECRET_POINTER_MESSAGE);
        return SQLITE_ERROR;
    }
    return result;
}

static jint registeredRawKey(JNIEnv* env, jlong jdb, jlong pointer, jint length) {
    if (length != RAW_KEY_SIZE) {
        throwIllegalArgumentException(env, "Key must be 32 bytes in size.");
        return SQLITE_ERROR;
    }
    return registeredSecretResult(env, selekt_secret_key(
        static_cast<sqlite3*>(pointerFromJLong(jdb)),
        static_cast<const unsigned char*>(pointerFromJLong(pointer)),
        length
    ));
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_allocateSecret(
    JNIEnv* env,
    [[maybe_unused]] jobject,
    jint size
) {
    if (size <= 0) {
        throwIllegalArgumentException(env, "Secret size must be positive.");
        return 0;
    }
    auto* p = selekt_secret_alloc(size);
    if (p == nullptr) {
        throwOutOfMemoryError(env, "allocateSecret");
        return 0;
    }
    return reinterpret_cast<jlong>(p);
}

extern "C" JNIEXPORT void JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_freeSecret(
    JNIEnv* env,
    [[maybe_unused]] jobject,
    jlong pointer,
    jint size
) {
    if (size <= 0) {
        throwIllegalArgumentException(env, "Secret size must be positive.");
        return;
    }
    if (selekt_secret_free(pointerFromJLong(pointer), size) != SQLITE_OK) {
        throwIllegalArgumentException(env, "Secret size must match the allocation size.");
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_storeSecret(
    JNIEnv* env,
    [[maybe_unused]] jobject,
    jlong pointer,
    jint capacity,
    jbyteArray jsource,
    jint length
) {
    if (const auto sourceLength = env->GetArrayLength(jsource);
        capacity < 0 || length < 0 || length > capacity || length > sourceLength) {
        throwIndexOutOfBoundsException(env, "storeSecret: length is out of bounds.");
        return;
    }
    try {
        AutoJSensitiveByteArray source(env, jsource, length);
        if (selekt_secret_store(pointerFromJLong(pointer), capacity, source.data(), length) != SQLITE_OK) {
            throwIndexOutOfBoundsException(env, "storeSecret: capacity does not match the allocation size.");
        }
    } catch (const JniOutOfMemoryError&) {
        return;
    } catch (const JniArrayLengthError&) {
        return;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_gitCommit(
    JNIEnv* env,
    jobject obj
) {
    return env->NewStringUTF(SELEKT_GIT_COMMIT);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_bindBlob(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index,
    jbyteArray jvalue,
    jint length
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    if (length < 0 || length > env->GetArrayLength(jvalue)) {
        throwIndexOutOfBoundsException(env, "Byte-array length is out of bounds.");
        return SQLITE_ERROR;
    }
    if (length == 0) {
        return sqlite3_bind_zeroblob(statement, index, 0);
    }
    if (length <= BLOB_BIND_STACK_CAPACITY) {
        std::array<jbyte, BLOB_BIND_STACK_CAPACITY> value;
        env->GetByteArrayRegion(jvalue, 0, length, value.data());
        if (env->ExceptionCheck()) {
            return SQLITE_ERROR;
        }
        // TRANSIENT lets SQLite reuse the statement's buffer without retaining stack memory.
        return sqlite3_bind_blob(statement, index, value.data(), length, SQLITE_TRANSIENT);
    }
    auto* value = sqlite3_malloc64(static_cast<sqlite3_uint64>(length));
    if (value == nullptr) {
        return SQLITE_NOMEM;
    }
    env->GetByteArrayRegion(jvalue, 0, length, static_cast<jbyte*>(value));
    if (env->ExceptionCheck()) {
        sqlite3_free(value);
        return SQLITE_ERROR;
    }
    // SQLite owns the copied prefix, including freeing it when binding fails.
    return sqlite3_bind_blob(statement, index, value, length, sqlite3_free);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_bindDouble(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index,
    jdouble jvalue
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    return sqlite3_bind_double(statement, index, jvalue);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_bindInt(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index,
    jint jvalue
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    return sqlite3_bind_int(statement, index, jvalue);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_bindInt64(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index,
    jlong jvalue
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    return sqlite3_bind_int64(statement, index, jvalue);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_bindNull(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    return sqlite3_bind_null(statement, index);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_bindParameterCount(
    JNIEnv* env,
    jobject obj,
    jlong jstatement
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    return sqlite3_bind_parameter_count(statement);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_bindParameterIndex(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jstring jname
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    auto name = getNativeCString(env, jname);
    if (name == nullptr) {
        return 0;
    }
    auto result = sqlite3_bind_parameter_index(statement, name.get());
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_bindTextAsciiDirect(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index,
    jstring jvalue
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    auto const length = env->GetStringLength(jvalue);
    if (length > DIRECT_ASCII_BIND_MAX_LENGTH) {
        return SQLITE_MISUSE;
    }
    auto const* characters = env->GetStringCritical(jvalue, nullptr);
    if (characters == nullptr) {
        if (!env->ExceptionCheck()) {
            throwOutOfMemoryError(env, "GetStringCritical");
        }
        return SQLITE_NOMEM;
    }
    std::array<std::byte, DIRECT_ASCII_BIND_MAX_LENGTH + 1> bytes{};
    bool asciiCompatible = true;
    jsize i = 0;
    while (i < length && asciiCompatible) {
        auto const character = characters[i];
        if (character < 0x80U) {
            bytes[static_cast<std::size_t>(i)] = static_cast<std::byte>(character);
        } else if (character >= 0xD800U && character <= 0xDFFFU) {
            auto const isSurrogatePair = character <= 0xDBFFU
                && i + 1 < length
                && characters[i + 1] >= 0xDC00U
                && characters[i + 1] <= 0xDFFFU;
            if (isSurrogatePair) {
                asciiCompatible = false;
            } else {
                bytes[static_cast<std::size_t>(i)] = std::byte{'?'};
            }
        } else {
            asciiCompatible = false;
        }
        ++i;
    }
    env->ReleaseStringCritical(jvalue, characters);
    if (!asciiCompatible) {
        return SQLITE_MISMATCH;
    }
    bytes[static_cast<std::size_t>(length)] = std::byte{0};
    auto const* text = static_cast<const char*>(static_cast<const void*>(bytes.data()));
    return sqlite3_bind_text64(
        statement,
        index,
        text,
        static_cast<sqlite3_uint64>(length),
        SQLITE_TRANSIENT,
        SQLITE_UTF8
    );
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_bindTextUtf8(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index,
    jbyteArray jvalue
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    auto const length = env->GetArrayLength(jvalue);
    if (length > sqlite3_limit(sqlite3_db_handle(statement), SQLITE_LIMIT_LENGTH, -1)) {
        return SQLITE_TOOBIG;
    }
    if (length <= TEXT_BIND_STACK_CAPACITY) {
        std::array<jbyte, TEXT_BIND_STACK_CAPACITY + 1> value;
        env->GetByteArrayRegion(jvalue, 0, length, value.data());
        if (env->ExceptionCheck()) {
            return SQLITE_ERROR;
        }
        value[static_cast<std::size_t>(length)] = 0;
        return sqlite3_bind_text64(
            statement,
            index,
            reinterpret_cast<const char*>(value.data()),
            static_cast<sqlite3_uint64>(length),
            SQLITE_TRANSIENT,
            SQLITE_UTF8
        );
    }
    auto const allocationSize = static_cast<sqlite3_uint64>(length) + 1U;
    auto* value = sqlite3_malloc64(allocationSize);
    if (value == nullptr) {
        return SQLITE_NOMEM;
    }
    env->GetByteArrayRegion(jvalue, 0, length, static_cast<jbyte*>(value));
    if (env->ExceptionCheck()) {
        sqlite3_free(value);
        // Preserve the pending Java exception: JNI propagates it and Java ignores this return value.
        return SQLITE_ERROR;
    }
    static_cast<std::byte*>(value)[length] = std::byte{0};
    return sqlite3_bind_text64(
        statement,
        index,
        static_cast<const char*>(value),
        static_cast<sqlite3_uint64>(length),
        sqlite3_free,
        SQLITE_UTF8
    );
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_bindZeroBlob(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index,
    jint length
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    return sqlite3_bind_zeroblob(statement, index, length);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_blobBytes(
    JNIEnv* env,
    jobject obj,
    jlong jblob
) {
    return sqlite3_blob_bytes(reinterpret_cast<sqlite3_blob*>(jblob));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_blobClose(
    JNIEnv* env,
    jobject obj,
    jlong jblob
) {
    return sqlite3_blob_close(reinterpret_cast<sqlite3_blob*>(jblob));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_blobOpen(
    JNIEnv* env,
    jobject obj,
    jlong jdb,
    jstring jname,
    jstring jtable,
    jstring jcolumn,
    jlong jrow,
    jint jflags,
    jlongArray jholder
) {
    if (!validateOutputHolder(env, jholder, "blobOpen: holder must contain at least one element.")) {
        return SQLITE_MISUSE;
    }
    sqlite3_blob* blob = nullptr;
    auto name = getNativeCString(env, jname);
    if (name == nullptr) {
        return SQLITE_NOMEM;
    }
    auto table = getNativeCString(env, jtable);
    if (table == nullptr) {
        return SQLITE_NOMEM;
    }
    auto column = getNativeCString(env, jcolumn);
    if (column == nullptr) {
        return SQLITE_NOMEM;
    }
    auto result = sqlite3_blob_open(
        reinterpret_cast<sqlite3*>(jdb),
        name.get(),
        table.get(),
        column.get(),
        jrow,
        jflags,
        &blob
    );
    if (result == SQLITE_OK) {
        if (!updateHolder(env, jholder, 0, reinterpret_cast<jlong>(blob))) {
            sqlite3_blob_close(blob);
        }
    }
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_blobRead(
    JNIEnv* env,
    jobject obj,
    jlong jBlob,
    jint jOffset,
    jbyteArray jDestination,
    jint jDestinationOffset,
    jint jLength
) {
    jsize arrayLength = env->GetArrayLength(jDestination);
    if (jLength < 0) {
        throwIllegalArgumentException(env, "blobRead: length must be non-negative");
        return SQLITE_ERROR;
    }
    if (jDestinationOffset < 0 || jLength > arrayLength || jDestinationOffset > arrayLength - jLength) {
        throwIndexOutOfBoundsException(env, "blobRead: offset/length out of bounds");
        return SQLITE_ERROR;
    }
    auto source = env->GetByteArrayElements(jDestination, nullptr);
    if (source == nullptr) {
        throwOutOfMemoryError(env, "GetByteArrayElements");
        return SQLITE_NOMEM;
    }
    auto result = sqlite3_blob_read(
        reinterpret_cast<sqlite3_blob*>(jBlob),
        source + jDestinationOffset,
        jLength,
        jOffset
    );
    env->ReleaseByteArrayElements(jDestination, source, 0);
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_blobReopen(
    JNIEnv* env,
    jobject obj,
    jlong jblob,
    jlong jrow
) {
    return sqlite3_blob_reopen(reinterpret_cast<sqlite3_blob*>(jblob), jrow);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_blobWrite(
    JNIEnv* env,
    jobject obj,
    jlong jBlob,
    jint jOffset,
    jbyteArray jSource,
    jint jSourceOffset,
    jint jLength
) {
    jsize arrayLength = env->GetArrayLength(jSource);
    if (jLength < 0) {
        throwIllegalArgumentException(env, "blobWrite: length must be non-negative");
        return SQLITE_ERROR;
    }
    if (jSourceOffset < 0 || jLength > arrayLength || jSourceOffset > arrayLength - jLength) {
        throwIndexOutOfBoundsException(env, "blobWrite: offset/length out of bounds");
        return SQLITE_ERROR;
    }
    auto source = env->GetByteArrayElements(jSource, nullptr);
    if (source == nullptr) {
        throwOutOfMemoryError(env, "GetByteArrayElements");
        return SQLITE_NOMEM;
    }
    auto result = sqlite3_blob_write(
        reinterpret_cast<sqlite3_blob*>(jBlob),
        source + jSourceOffset,
        jLength,
        jOffset
    );
    env->ReleaseByteArrayElements(jSource, source, JNI_ABORT);
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_busyTimeout(
    JNIEnv* env,
    jobject clazz,
    jlong jdb,
    jint millis
) {
    return sqlite3_busy_timeout(reinterpret_cast<sqlite3*>(jdb), millis);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_changes(
    JNIEnv* env,
    jobject obj,
    jlong jdb
) {
    return sqlite3_changes(reinterpret_cast<sqlite3*>(jdb));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_clearBindings(
    JNIEnv* env,
    jobject obj,
    jlong jstatement
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    return sqlite3_clear_bindings(statement);
}

static void freeCommitListenerContext(void* ctx);

struct ProgressHandlerContext {
    JavaVM* vm = nullptr;
    std::mutex mutex;
    jobject handler = nullptr;
    jmethodID onProgressMethod = nullptr;
};

static void freeProgressHandlerContext(ProgressHandlerContext* ctx) {
    if (ctx != nullptr) {
        JavaVM* vm = ctx->vm;
        void* envVoid = nullptr;
        JNIEnv* env = nullptr;
        bool didAttach = false;
        if (vm->GetEnv(&envVoid, JNI_VERSION_1_6) != JNI_OK) {
#ifdef __ANDROID__
            didAttach = vm->AttachCurrentThread(&env, nullptr) == JNI_OK;
#else
            void* attachedEnv = nullptr;
            if (vm->AttachCurrentThread(&attachedEnv, nullptr) == JNI_OK) {
                env = static_cast<JNIEnv*>(attachedEnv);
                didAttach = true;
            }
#endif
        } else {
            env = static_cast<JNIEnv*>(envVoid);
        }
        if (env != nullptr && ctx->handler != nullptr) {
            env->DeleteGlobalRef(ctx->handler);
        }
        delete ctx;
        if (didAttach) {
            vm->DetachCurrentThread();
        }
    }
}

static int progressHandlerCallback(void* ctx) {
    auto context = static_cast<ProgressHandlerContext*>(ctx);
    auto vm = context->vm;
    JNIEnv* env = nullptr;
    bool didAttach = false;
#ifdef __ANDROID__
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        didAttach = vm->AttachCurrentThread(&env, nullptr) == JNI_OK;
        if (!didAttach) {
            return 1;
        }
    }
#else
    void* envVoid = nullptr;
    if (vm->GetEnv(&envVoid, JNI_VERSION_1_6) != JNI_OK) {
        void* attachedEnv = nullptr;
        if (vm->AttachCurrentThread(&attachedEnv, nullptr) == JNI_OK) {
            env = static_cast<JNIEnv*>(attachedEnv);
            didAttach = true;
        } else {
            return 1;
        }
    } else {
        env = static_cast<JNIEnv*>(envVoid);
    }
#endif
    jobject handler = nullptr;
    jmethodID onProgressMethod = nullptr;
    {
        std::scoped_lock lock(context->mutex);
        handler = env->NewLocalRef(context->handler);
        onProgressMethod = context->onProgressMethod;
    }
    jint result = 1;
    if (handler != nullptr) {
        result = env->CallIntMethod(handler, onProgressMethod);
        env->DeleteLocalRef(handler);
    }
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        result = 1;
    }
    if (didAttach) {
        vm->DetachCurrentThread();
    }
    return result;
}

static std::mutex progressHandlerMapMutex;
static std::unordered_map<sqlite3*, ProgressHandlerContext*> progressHandlerMap;

static ProgressHandlerContext* detachProgressHandler(sqlite3* db) {
    std::scoped_lock lock(progressHandlerMapMutex);
    sqlite3_progress_handler(db, 0, nullptr, nullptr);
    auto it = progressHandlerMap.find(db);
    if (it == progressHandlerMap.end()) {
        return nullptr;
    }
    auto context = it->second;
    progressHandlerMap.erase(it);
    return context;
}

static void deactivateProgressHandler(JNIEnv* env, sqlite3* db) {
    // Retain the native context until close, but release the registered handler's object graph immediately.
    jobject oldHandler = nullptr;
    {
        std::scoped_lock lock(progressHandlerMapMutex);
        sqlite3_progress_handler(db, 0, nullptr, nullptr);
        auto it = progressHandlerMap.find(db);
        if (it != progressHandlerMap.end()) {
            std::scoped_lock contextLock(it->second->mutex);
            oldHandler = it->second->handler;
            it->second->handler = nullptr;
            it->second->onProgressMethod = nullptr;
        }
    }
    if (oldHandler != nullptr) {
        env->DeleteGlobalRef(oldHandler);
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_closeV2(
    JNIEnv* env,
    jobject jobj,
    jlong jdb
) {
    auto db = reinterpret_cast<sqlite3*>(jdb);
    freeProgressHandlerContext(detachProgressHandler(db));
    void* commitCtx = sqlite3_commit_hook(db, nullptr, nullptr);
    sqlite3_rollback_hook(db, nullptr, nullptr);
    freeCommitListenerContext(commitCtx);
    return sqlite3_close_v2(db);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnBlob(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    auto result = sqlite3_column_blob(statement, index);
    auto size = sqlite3_column_bytes(statement, index);
    if (size == 0) {
        return sqlite3_column_type(statement, index) == SQLITE_NULL ? nullptr : env->NewByteArray(0);
    }
    return result == nullptr ? nullptr : newByteArray(env, result, size);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnBytes(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint jindex
) {
    return sqlite3_column_bytes(reinterpret_cast<sqlite3_stmt*>(jstatement), jindex);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnCount(
    JNIEnv* env,
    jobject obj,
    jlong jstatement
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    return sqlite3_column_count(statement);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnDatabaseName(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index
) {
    auto name = sqlite3_column_database_name(reinterpret_cast<sqlite3_stmt*>(jstatement), index);
    return name != nullptr ? env->NewStringUTF(name) : nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnDeclType(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index
) {
    auto type = sqlite3_column_decltype(reinterpret_cast<sqlite3_stmt*>(jstatement), index);
    return type != nullptr ? env->NewStringUTF(type) : nullptr;
}

extern "C" JNIEXPORT jdouble JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnDouble(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    return sqlite3_column_double(statement, index);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnInt(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    return sqlite3_column_int(statement, index);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnInt64(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    return sqlite3_column_int64(statement, index);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnName(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    auto name = sqlite3_column_name(statement, index);
    return name != nullptr ? env->NewStringUTF(name) : nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnOriginName(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index
) {
    auto name = sqlite3_column_origin_name(reinterpret_cast<sqlite3_stmt*>(jstatement), index);
    return name != nullptr ? env->NewStringUTF(name) : nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnTableName(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index
) {
    auto name = sqlite3_column_table_name(reinterpret_cast<sqlite3_stmt*>(jstatement), index);
    return name != nullptr ? env->NewStringUTF(name) : nullptr;
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnTextOptimized(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    auto text = sqlite3_column_text(statement, index);
    if (text == nullptr) {
        return nullptr;
    }
    auto length = sqlite3_column_bytes(statement, index);
#if defined(__aarch64__) || defined(__x86_64__) || defined(_M_X64)
    if (length > 0 && length <= DIRECT_ASCII_COLUMN_MAX_LENGTH) {
        std::array<jchar, DIRECT_ASCII_COLUMN_MAX_LENGTH> characters;
        if (tryWidenAscii(text, characters.data(), length)) {
            return env->NewString(characters.data(), length);
        }
    }
#endif
    return newByteArray(env, text, length);
}

namespace {
    bool validatePackedTextRequest(JNIEnv* env, jint count, jbyteArray packedText) {
        if (packedText == nullptr) {
            throwIllegalArgumentException(env, "Packed text buffer must not be null.");
            return false;
        }
        if (count < 0 || count > MAX_PACKED_TEXT_COLUMNS) {
            throwIllegalArgumentException(env, "Packed text column count is out of bounds.");
            return false;
        }
        if (env->GetArrayLength(packedText) < count * (DIRECT_ASCII_COLUMN_MAX_LENGTH + 1)) {
            throwIllegalArgumentException(env, "Packed text buffer is too small.");
            return false;
        }
        return true;
    }

    bool packColumnTexts(
        JNIEnv* env,
        sqlite3_stmt* statement,
        jint firstColumn,
        jint count,
        jbyteArray jpackedText,
        bool preserveStorageClasses
    ) {
        std::array<const unsigned char*, MAX_PACKED_TEXT_COLUMNS> texts{};
        std::array<jint, MAX_PACKED_TEXT_COLUMNS> byteLengths{};
        for (jint offset = 0; offset < count; ++offset) {
            auto const column = firstColumn + offset;
            if (preserveStorageClasses) {
                auto const type = sqlite3_column_type(statement, column);
                if (type == SQLITE_NULL) {
                    byteLengths[offset] = -1;
                    continue;
                }
                if (type != SQLITE_TEXT) {
                    byteLengths[offset] = -2;
                    continue;
                }
            }
            auto text = sqlite3_column_text(statement, column);
            texts[offset] = text;
            byteLengths[offset] = text == nullptr ? -1 : sqlite3_column_bytes(statement, column);
        }

        // Resolve every SQLite pointer before pinning. The critical section performs CPU/memory work only and
        // contains no SQLite or JNI calls until the matching release.
        auto packedText = static_cast<unsigned char*>(env->GetPrimitiveArrayCritical(jpackedText, nullptr));
        if (packedText == nullptr) {
            throwOutOfMemoryError(env, "GetPrimitiveArrayCritical packed text");
            return false;
        }
        jint packedOffset = count;
        for (jint offset = 0; offset < count; ++offset) {
            auto const byteLength = byteLengths[offset];
            if (byteLength == -1) {
                packedText[offset] = PACKED_TEXT_NULL;
            } else if (byteLength == -2) {
                packedText[offset] = PACKED_TEXT_DEFERRED;
            } else if (
                byteLength <= DIRECT_ASCII_COLUMN_MAX_LENGTH
                && tryCopyAscii(texts[offset], packedText + packedOffset, byteLength)
            ) {
                packedText[offset] = static_cast<unsigned char>(byteLength);
                packedOffset += byteLength;
            } else {
                packedText[offset] = PACKED_TEXT_EXACT;
            }
        }

        env->ReleasePrimitiveArrayCritical(jpackedText, packedText, 0);
        return true;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnTextsAsciiPacked(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint firstColumn,
    jint count,
    jbyteArray jpackedText
) {
    if (!validatePackedTextRequest(env, count, jpackedText) || count == 0) {
        return;
    }

    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    packColumnTexts(env, statement, firstColumn, count, jpackedText, false);
}

extern "C" JNIEXPORT void JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnTextValuesAsciiPacked(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint firstColumn,
    jint count,
    jbyteArray jpackedText
) {
    if (!validatePackedTextRequest(env, count, jpackedText) || count == 0) {
        return;
    }

    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    packColumnTexts(env, statement, firstColumn, count, jpackedText, true);
}

extern "C" JNIEXPORT void selekt_column_text_batch(
    sqlite3_stmt* statement,
    std::int32_t firstColumn,
    std::int32_t count,
    const unsigned char** texts,
    std::int32_t* lengths
) {
    for (std::int32_t offset = 0; offset < count; ++offset) {
        auto text = sqlite3_column_text(statement, firstColumn + offset);
        texts[offset] = text;
        lengths[offset] = text == nullptr ? 0 : sqlite3_column_bytes(statement, firstColumn + offset);
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnType(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint index
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    return sqlite3_column_type(statement, index);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_columnValue(
    JNIEnv* env,
    jobject obj,
    jlong statement,
    jint index
) {
    return reinterpret_cast<jlong>(sqlite3_column_value(reinterpret_cast<sqlite3_stmt*>(statement), index));
}

struct CommitListenerContext {
    JavaVM* vm;
    jobject listener;
    jmethodID onCommitMethod;
    jmethodID onRollbackMethod;
};

static JNIEnv* getEnvOrAttach(JavaVM* vm, bool& didAttach) {
    didAttach = false;
    if (void* envVoid = nullptr; vm->GetEnv(&envVoid, JNI_VERSION_1_6) == JNI_OK) {
        return static_cast<JNIEnv*>(envVoid);
    }
#ifdef __ANDROID__
    if (JNIEnv* env = nullptr; vm->AttachCurrentThread(&env, nullptr) == JNI_OK) {
        didAttach = true;
        return env;
    }
#else
    if (void* attachedEnv = nullptr; vm->AttachCurrentThread(&attachedEnv, nullptr) == JNI_OK) {
        didAttach = true;
        return static_cast<JNIEnv*>(attachedEnv);
    }
#endif
    return nullptr;
}

static void freeCommitListenerContext(void* ctx) {
    if (ctx != nullptr) {
        auto context = static_cast<CommitListenerContext*>(ctx);
        bool didAttach = false;
        if (auto env = getEnvOrAttach(context->vm, didAttach); env != nullptr) {
            env->DeleteGlobalRef(context->listener);
        }
        auto vm = context->vm;
        delete context;
        if (didAttach) {
            vm->DetachCurrentThread();
        }
    }
}

static int commitHookCallback(void* ctx) {
    auto context = static_cast<CommitListenerContext*>(ctx);
    bool didAttach = false;
    auto env = getEnvOrAttach(context->vm, didAttach);
    if (env == nullptr) {
        return 1;
    }
    jint result = env->CallIntMethod(context->listener, context->onCommitMethod);
    if (env->ExceptionCheck()) {
        result = 1;
    }
    if (didAttach) {
        context->vm->DetachCurrentThread();
    }
    return result;
}

static void rollbackHookCallback(void* ctx) {
    auto context = static_cast<CommitListenerContext*>(ctx);
    bool didAttach = false;
    auto env = getEnvOrAttach(context->vm, didAttach);
    if (env == nullptr) {
        return;
    }
    env->CallVoidMethod(context->listener, context->onRollbackMethod);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    if (didAttach) {
        context->vm->DetachCurrentThread();
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_commitHook(
    JNIEnv* env,
    jobject obj,
    jlong jdb,
    jboolean enabled,
    jobject listener
) {
    auto db = reinterpret_cast<sqlite3*>(jdb);
    if (!enabled) {
        void* oldContext = sqlite3_commit_hook(db, nullptr, nullptr);
        sqlite3_rollback_hook(db, nullptr, nullptr);
        freeCommitListenerContext(oldContext);
        return SQLITE_OK;
    }
    if (listener == nullptr) {
        return SQLITE_ERROR;
    }
    jclass listenerClass = env->GetObjectClass(listener);
    jmethodID onCommitMethod = env->GetMethodID(listenerClass, "onCommit", "()I");
    jmethodID onRollbackMethod = env->GetMethodID(listenerClass, "onRollback", "()V");
    env->DeleteLocalRef(listenerClass);
    if (onCommitMethod == nullptr || onRollbackMethod == nullptr) {
        env->ExceptionClear();
        return SQLITE_ERROR;
    }
    auto context = new (std::nothrow) CommitListenerContext;
    if (context == nullptr) {
        throwOutOfMemoryError(env, "CommitListenerContext allocation");
        return SQLITE_NOMEM;
    }
    env->GetJavaVM(&context->vm);
    context->listener = env->NewGlobalRef(listener);
    if (context->listener == nullptr) {
        delete context;
        throwOutOfMemoryError(env, "NewGlobalRef");
        return SQLITE_NOMEM;
    }
    context->onCommitMethod = onCommitMethod;
    context->onRollbackMethod = onRollbackMethod;
    void* oldContext = sqlite3_commit_hook(db, commitHookCallback, context);
    sqlite3_rollback_hook(db, rollbackHookCallback, context);
    freeCommitListenerContext(oldContext);
    return SQLITE_OK;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_databaseHandle(
    JNIEnv* env,
    jobject obj,
    jlong jstatement
) {
    return reinterpret_cast<jlong>(sqlite3_db_handle(reinterpret_cast<sqlite3_stmt*>(jstatement)));
}

static bool isBooleanDbConfigOp(int op) {
    switch (op) {
        case SQLITE_DBCONFIG_ENABLE_FKEY:
        case SQLITE_DBCONFIG_ENABLE_TRIGGER:
        case SQLITE_DBCONFIG_ENABLE_FTS3_TOKENIZER:
        case SQLITE_DBCONFIG_ENABLE_LOAD_EXTENSION:
        case SQLITE_DBCONFIG_NO_CKPT_ON_CLOSE:
        case SQLITE_DBCONFIG_ENABLE_QPSG:
        case SQLITE_DBCONFIG_TRIGGER_EQP:
        case SQLITE_DBCONFIG_RESET_DATABASE:
        case SQLITE_DBCONFIG_DEFENSIVE:
        case SQLITE_DBCONFIG_WRITABLE_SCHEMA:
        case SQLITE_DBCONFIG_LEGACY_ALTER_TABLE:
        case SQLITE_DBCONFIG_DQS_DML:
        case SQLITE_DBCONFIG_DQS_DDL:
        case SQLITE_DBCONFIG_ENABLE_VIEW:
        case SQLITE_DBCONFIG_LEGACY_FILE_FORMAT:
        case SQLITE_DBCONFIG_TRUSTED_SCHEMA:
        case SQLITE_DBCONFIG_STMT_SCANSTATUS:
        case SQLITE_DBCONFIG_REVERSE_SCANORDER:
            return true;
        default:
            return false;
    }
}

extern "C" JNIEXPORT int selekt_database_config(sqlite3* db, int op, int value) {
    if (!isBooleanDbConfigOp(op)) {
        return SQLITE_ERROR;
    }
    return sqlite3_db_config(db, op, value, nullptr);
}

extern "C" JNIEXPORT int selekt_session_enable_rowid(sqlite3_session* session) {
    if (session == nullptr) {
        return SQLITE_MISUSE;
    }
    int enabled = 1;
    return sqlite3session_object_config(session, SQLITE_SESSION_OBJCONFIG_ROWID, &enabled);
}

namespace {
int validateChangesetValues(sqlite3_changeset_iter* iterator, int operation, int columns) {
    for (int column = 0; column < columns; ++column) {
        sqlite3_value* value = nullptr;
        if (operation != SQLITE_INSERT) {
            int const result = sqlite3changeset_old(iterator, column, &value);
            if (result != SQLITE_OK) {
                return result;
            }
        }
        if (operation != SQLITE_DELETE) {
            int const result = sqlite3changeset_new(iterator, column, &value);
            if (result != SQLITE_OK) {
                return result;
            }
        }
    }
    return SQLITE_OK;
}

/** Owns a copy of the table name and primary-key flags of the most recent changeset block. */
struct ChangesetTableShape {
    char* table = nullptr;
    unsigned char* primaryKey = nullptr;
    int columns = 0;

    ChangesetTableShape() = default;
    ChangesetTableShape(const ChangesetTableShape&) = delete;
    ChangesetTableShape& operator=(const ChangesetTableShape&) = delete;

    ~ChangesetTableShape() {
        sqlite3_free(table);
        sqlite3_free(primaryKey);
    }

    bool continues(const char* name) const {
        return table != nullptr && sqlite3_stricmp(table, name) == 0;
    }

    bool agrees(const unsigned char* flags, int count) const {
        return count == columns && std::memcmp(flags, primaryKey, count) == 0;
    }

    int remember(const char* name, const unsigned char* flags, int count) {
        sqlite3_free(table);
        sqlite3_free(primaryKey);
        table = sqlite3_mprintf("%s", name);
        primaryKey = static_cast<unsigned char*>(sqlite3_malloc(count));
        if (table == nullptr || primaryKey == nullptr) {
            return SQLITE_NOMEM;
        }
        std::memcpy(primaryKey, flags, count);
        columns = count;
        return SQLITE_OK;
    }
};

int validateChangesetRecord(sqlite3_changeset_iter* iterator, ChangesetTableShape* previous) {
    const char* table = nullptr;
    int columns = 0;
    int operation = 0;
    int indirect = 0;
    int result = sqlite3changeset_op(iterator, &table, &columns, &operation, &indirect);
    if (result != SQLITE_OK) {
        return result;
    }
    if (table == nullptr || columns <= 0) {
        return SQLITE_CORRUPT;
    }
    unsigned char* primaryKey = nullptr;
    int primaryKeyColumns = 0;
    result = sqlite3changeset_pk(iterator, &primaryKey, &primaryKeyColumns);
    if (result != SQLITE_OK) {
        return result;
    }
    if (primaryKey == nullptr || primaryKeyColumns != columns) {
        return SQLITE_CORRUPT;
    }
    if (previous->continues(table)) {
        if (!previous->agrees(primaryKey, columns)) {
            return SQLITE_CORRUPT;
        }
    } else {
        result = previous->remember(table, primaryKey, columns);
        if (result != SQLITE_OK) {
            return result;
        }
    }
    return validateChangesetValues(iterator, operation, columns);
}
}

/**
 * Checks that every record of a changeset or patchset parses, without consulting any database. Consecutive blocks
 * naming the same table must also agree on column count and primary-key layout, so a consumer that resolves a table
 * once per run of blocks sees one consistent shape. The changeset is only read; it is non-const because SQLite's
 * iterator API is.
 */
extern "C" JNIEXPORT int selekt_changeset_validate(int size, void* changeset) {
    if (size < 0 || (size > 0 && changeset == nullptr)) {
        return SQLITE_MISUSE;
    }
    if (size == 0) {
        return SQLITE_OK;
    }
    sqlite3_changeset_iter* iterator = nullptr;
    int result = sqlite3changeset_start(&iterator, size, changeset);
    if (result != SQLITE_OK) {
        return result;
    }
    ChangesetTableShape previous;
    int step = sqlite3changeset_next(iterator);
    while (step == SQLITE_ROW && result == SQLITE_OK) {
        result = validateChangesetRecord(iterator, &previous);
        if (result == SQLITE_OK) {
            step = sqlite3changeset_next(iterator);
        }
    }
    if (result == SQLITE_OK && step != SQLITE_DONE) {
        result = step;
    }
    int const finalizeResult = sqlite3changeset_finalize(iterator);
    return result == SQLITE_OK ? finalizeResult : result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_sessionCreate(
    JNIEnv* env,
    jobject,
    jlong jdb,
    jstring jdatabaseName,
    jlongArray jholder
) {
    if (!validateOutputHolder(env, jholder, "sessionCreate: holder must contain at least one element.")) {
        return SQLITE_MISUSE;
    }
    auto databaseName = getNativeCString(env, jdatabaseName);
    if (databaseName == nullptr) {
        return SQLITE_NOMEM;
    }
    sqlite3_session* session = nullptr;
    auto const result = sqlite3session_create(reinterpret_cast<sqlite3*>(jdb), databaseName.get(), &session);
    if (result == SQLITE_OK) {
        if (!updateHolder(env, jholder, 0, reinterpret_cast<jlong>(session))) {
            sqlite3session_delete(session);
        }
    }
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_sessionEnableRowId(
    JNIEnv*,
    jobject,
    jlong jsession
) {
    return selekt_session_enable_rowid(reinterpret_cast<sqlite3_session*>(jsession));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_sessionAttach(
    JNIEnv* env,
    jobject,
    jlong jsession,
    jstring jtable
) {
    if (jtable == nullptr) {
        return sqlite3session_attach(reinterpret_cast<sqlite3_session*>(jsession), nullptr);
    }
    auto table = getNativeCString(env, jtable);
    if (table == nullptr) {
        return SQLITE_NOMEM;
    }
    auto const result = sqlite3session_attach(reinterpret_cast<sqlite3_session*>(jsession), table.get());
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_sessionChangeset(
    JNIEnv* env,
    jobject,
    jlong jsession,
    jobjectArray jholder
) {
    if (!validateOutputHolder(env, jholder, "sessionChangeset: holder must contain at least one element.")) {
        return SQLITE_MISUSE;
    }
    int size = 0;
    void* changeset = nullptr;
    auto const result = sqlite3session_changeset(reinterpret_cast<sqlite3_session*>(jsession), &size, &changeset);
    if (result != SQLITE_OK) {
        return result;
    }
    auto bytes = env->NewByteArray(size);
    if (bytes == nullptr) {
        sqlite3_free(changeset);
        throwOutOfMemoryError(env, "NewByteArray");
        return SQLITE_NOMEM;
    }
    if (size > 0) {
        env->SetByteArrayRegion(bytes, 0, size, static_cast<const jbyte*>(changeset));
    }
    sqlite3_free(changeset);
    if (env->ExceptionCheck()) {
        env->DeleteLocalRef(bytes);
        return SQLITE_ERROR;
    }
    env->SetObjectArrayElement(jholder, 0, bytes);
    env->DeleteLocalRef(bytes);
    return env->ExceptionCheck() ? SQLITE_ERROR : SQLITE_OK;
}

extern "C" JNIEXPORT void JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_sessionDelete(
    JNIEnv*,
    jobject,
    jlong jsession
) {
    sqlite3session_delete(reinterpret_cast<sqlite3_session*>(jsession));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_changesetValidate(
    JNIEnv* env,
    jobject,
    jbyteArray jchangeset
) {
    auto const size = env->GetArrayLength(jchangeset);
    if (size == 0) {
        return SQLITE_OK;
    }
    auto bytes = env->GetByteArrayElements(jchangeset, nullptr);
    if (bytes == nullptr) {
        throwOutOfMemoryError(env, "GetByteArrayElements");
        return SQLITE_NOMEM;
    }
    auto const result = selekt_changeset_validate(size, bytes);
    env->ReleaseByteArrayElements(jchangeset, bytes, JNI_ABORT);
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_databaseConfig(
    JNIEnv* env,
    jobject obj,
    jlong jdb,
    jint op,
    jint value
) {
    if (!isBooleanDbConfigOp(static_cast<int>(op))) {
        char msg[64];
        snprintf(msg, sizeof(msg), "Unsupported sqlite3_db_config op: %d", static_cast<int>(op));
        throwIllegalArgumentException(env, msg);
        return SQLITE_ERROR;
    }
    return selekt_database_config(
        reinterpret_cast<sqlite3*>(jdb),
        static_cast<int>(op),
        static_cast<int>(value)
    );
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_databaseReadOnly(
    JNIEnv* env,
    jobject clazz,
    jlong jdb,
    jstring jname
) {
    auto name = getNativeCString(env, jname);
    if (name == nullptr) {
        return -1;
    }
    auto result = sqlite3_db_readonly(reinterpret_cast<sqlite3*>(jdb), name.get());
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_databaseReleaseMemory(
    JNIEnv* env,
    jobject clazz,
    jlong jdb
) {
    return sqlite3_db_release_memory(reinterpret_cast<sqlite3*>(jdb));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_databaseStatus(
    JNIEnv* env,
    jobject obj,
    jlong jdatabase,
    jint op,
    jboolean reset,
    jintArray holder
) {
    if (env->GetArrayLength(holder) < 2) {
        throwIndexOutOfBoundsException(env, "databaseStatus: holder must contain at least two elements.");
        return SQLITE_MISUSE;
    }
    int current = 0;
    int highWater = 0;
    int result = sqlite3_db_status(
        reinterpret_cast<sqlite3*>(jdatabase),
        op,
        &current,
        &highWater,
        reset
    );
    if (result == SQLITE_OK) {
        jint values[] = { current, highWater };
        env->SetIntArrayRegion(holder, 0, 2, values);
    }
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_errorCode(
    JNIEnv* env,
    jobject clazz,
    jlong jdb
) {
    return sqlite3_errcode(reinterpret_cast<sqlite3*>(jdb));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_errorMessage(
    JNIEnv* env,
    jobject clazz,
    jlong jdb
) {
    auto msg = sqlite3_errmsg(reinterpret_cast<sqlite3*>(jdb));
    return msg != nullptr ? env->NewStringUTF(msg) : nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_expandedSql(
    JNIEnv* env,
    jobject clazz,
    jlong jstatement
) {
    auto sql = sqlite3_expanded_sql(reinterpret_cast<sqlite3_stmt*>(jstatement));
    if (sql == nullptr) {
        return nullptr;
    }
    auto result = env->NewStringUTF(sql);
    sqlite3_free(sql);
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_exec(
    JNIEnv* env,
    jobject jobj,
    jlong jdb,
    jstring jquery
) {
    auto query = getNativeCString(env, jquery);
    if (query == nullptr) {
        return SQLITE_NOMEM;
    }
    auto result = sqlite3_exec(reinterpret_cast<sqlite3*>(jdb), query.get(), nullptr, nullptr, nullptr);
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_extendedErrorCode(
    JNIEnv* env,
    jobject clazz,
    jlong jdb
) {
    return sqlite3_extended_errcode(reinterpret_cast<sqlite3*>(jdb));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_extendedResultCodes(
    JNIEnv* env,
    jobject clazz,
    jlong jdb,
    jint onOff
) {
    return sqlite3_extended_result_codes(reinterpret_cast<sqlite3*>(jdb), onOff);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_finalize(
    JNIEnv* env,
    jobject obj,
    jlong jstatement
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    return sqlite3_finalize(statement);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_getAutocommit(
    JNIEnv* env,
    jobject obj,
    jlong jdb
) {
    return sqlite3_get_autocommit(reinterpret_cast<sqlite3*>(jdb));
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_hardHeapLimit64(
    JNIEnv* env,
    jobject obj
) {
    return sqlite3_hard_heap_limit64(-1);
}

extern "C" JNIEXPORT void JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_interrupt(
    JNIEnv* env,
    jobject obj,
    jlong jdb
) {
    sqlite3_interrupt(reinterpret_cast<sqlite3*>(jdb));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_isInterrupted(
    JNIEnv* env,
    jobject obj,
    jlong jdb
) {
    return sqlite3_is_interrupted(reinterpret_cast<sqlite3*>(jdb));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_key(
    JNIEnv* env,
    jobject jobj,
    jlong jdb,
    jbyteArray jkey,
    jint length
) {
    try {
        AutoJSensitiveByteArray key(env, jkey, length);
        return sqlite3_key(reinterpret_cast<sqlite3*>(jdb), key.data(), key.length());
    } catch (const JniOutOfMemoryError&) {
        return SQLITE_NOMEM;
    } catch (const JniArrayLengthError&) {
        return SQLITE_ERROR;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_keyConventionally(
    JNIEnv* env,
    jobject jobj,
    jlong jdb,
    jbyteArray jkey,
    jint length
) {
    return rawKey(env, jdb, jkey, length);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_keyConventionallyAt(
    JNIEnv* env,
    jobject jobj,
    jlong jdb,
    jlong pointer,
    jint length
) {
    return registeredRawKey(env, jdb, pointer, length);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_keywordCount(
    JNIEnv* env,
    jobject jobj
) {
    return sqlite3_keyword_count();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_lastInsertRowId(
    JNIEnv* env,
    jobject obj,
    jlong jdb
) {
    return sqlite3_last_insert_rowid(reinterpret_cast<sqlite3*>(jdb));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_libVersion(
    JNIEnv* env,
    jobject jobj
) {
    return env->NewStringUTF(sqlite3_libversion());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_libVersionNumber(
    JNIEnv* env,
    jobject jobj
) {
    return sqlite3_libversion_number();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_memoryUsed(
    JNIEnv* env,
    jobject jobj
) {
    return sqlite3_memory_used();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_openV2(
    JNIEnv* env,
    jobject jobj,
    jstring jfilename,
    jint jflags,
    jlongArray dbHolder
) {
    if (!validateOutputHolder(env, dbHolder, "openV2: holder must contain at least one element.")) {
        return SQLITE_MISUSE;
    }
    sqlite3* db = nullptr;
    auto filename = getNativeCString(env, jfilename);
    if (filename == nullptr) {
        return SQLITE_NOMEM;
    }
    auto result = sqlite3_open_v2(filename.get(), &db, jflags, nullptr);
    if (result == SQLITE_OK) {
        if (!updateHolder(env, dbHolder, 0, reinterpret_cast<jlong>(db))) {
            sqlite3_close_v2(db);
        }
    } else if (db != nullptr) {
        sqlite3_close_v2(db);
    }
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_prepareV2(
    JNIEnv* env,
    jobject obj,
    jlong jdb,
    jstring jsql,
    jint jlength,
    jlongArray statementHolder
) {
    if (!validateOutputHolder(env, statementHolder, "prepareV2: holder must contain at least one element.")) {
        return SQLITE_MISUSE;
    }
    sqlite3_stmt* statement = nullptr;
    auto sql = getNativeCString(env, jsql);
    if (sql == nullptr) {
        return SQLITE_NOMEM;
    }
    auto result = sqlite3_prepare_v2(reinterpret_cast<sqlite3*>(jdb), sql.get(), -1, &statement, nullptr);
    if (result == SQLITE_OK) {
        if (!updateHolder(env, statementHolder, 0, reinterpret_cast<jlong>(statement))) {
            sqlite3_finalize(statement);
        }
    }
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_progressHandler(
    JNIEnv* env,
    jobject obj,
    jlong jdb,
    jint instructionCount,
    jobject handler
) {
    auto db = reinterpret_cast<sqlite3*>(jdb);
    bool const unregister = (handler == nullptr || instructionCount <= 0);
    if (unregister) {
        deactivateProgressHandler(env, db);
        return;
    }
    jclass handlerClass = env->GetObjectClass(handler);
    jmethodID onProgressMethod = env->GetMethodID(handlerClass, "onProgress", "()I");
    if (onProgressMethod == nullptr) {
        deactivateProgressHandler(env, db);
        return;
    }
    auto globalHandler = env->NewGlobalRef(handler);
    if (globalHandler == nullptr) {
        deactivateProgressHandler(env, db);
        throwOutOfMemoryError(env, "NewGlobalRef");
        return;
    }
    jobject oldHandler = nullptr;
    {
        std::scoped_lock lock(progressHandlerMapMutex);
        auto it = progressHandlerMap.find(db);
        ProgressHandlerContext* context = nullptr;
        if (it != progressHandlerMap.end()) {
            context = it->second;
        } else {
            context = new (std::nothrow) ProgressHandlerContext;
            if (context == nullptr) {
                env->DeleteGlobalRef(globalHandler);
                sqlite3_progress_handler(db, 0, nullptr, nullptr);
                throwOutOfMemoryError(env, "ProgressHandlerContext allocation");
                return;
            }
            env->GetJavaVM(&context->vm);
            try {
                progressHandlerMap.emplace(db, context);
            } catch (std::bad_alloc const&) {
                delete context;
                env->DeleteGlobalRef(globalHandler);
                sqlite3_progress_handler(db, 0, nullptr, nullptr);
                throwOutOfMemoryError(env, "Progress handler registration");
                return;
            }
        }
        {
            std::scoped_lock contextLock(context->mutex);
            oldHandler = context->handler;
            context->handler = globalHandler;
            context->onProgressMethod = onProgressMethod;
        }
        sqlite3_progress_handler(db, instructionCount, progressHandlerCallback, context);
    }
    if (oldHandler != nullptr) {
        env->DeleteGlobalRef(oldHandler);
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_rawKey(
    JNIEnv* env,
    jobject jobj,
    jlong jdb,
    jbyteArray jkey,
    jint keyLength
) {
    return rawKey(env, jdb, jkey, keyLength);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_rawKeyAt(
    JNIEnv* env,
    jobject jobj,
    jlong jdb,
    jlong pointer,
    jint length
) {
    return registeredRawKey(env, jdb, pointer, length);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_rekey(
    JNIEnv* env,
    jobject jobj,
    jlong jdb,
    jbyteArray jkey,
    jint length
) {
    try {
        AutoJSensitiveByteArray key(env, jkey, length);
        if (key.length() == 0) {
            return sqlite3_rekey(reinterpret_cast<sqlite3*>(jdb), nullptr, key.length());
        }
        return sqlite3_rekey(reinterpret_cast<sqlite3*>(jdb), key.data(), key.length());
    } catch (const JniOutOfMemoryError&) {
        return SQLITE_NOMEM;
    } catch (const JniArrayLengthError&) {
        return SQLITE_ERROR;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_rekeyAt(
    JNIEnv* env,
    jobject jobj,
    jlong jdb,
    jlong pointer,
    jint length
) {
    if (length != 0 && length != RAW_KEY_SIZE) {
        throwIllegalArgumentException(env, "Key must be 32 bytes in size.");
        return SQLITE_ERROR;
    }
    return registeredSecretResult(env, selekt_secret_rekey(
        static_cast<sqlite3*>(pointerFromJLong(jdb)),
        static_cast<const unsigned char*>(pointerFromJLong(pointer)),
        length
    ));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_releaseMemory(
    JNIEnv* env,
    jobject clazz,
    jint bytes
) {
    return sqlite3_release_memory(bytes);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_reset(
    JNIEnv* env,
    jobject clazz,
    jlong jstatement
) {
    return sqlite3_reset(reinterpret_cast<sqlite3_stmt*>(jstatement));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_resetAndClearBindings(
    JNIEnv* env,
    jobject clazz,
    jlong jstatement
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    auto const result = sqlite3_reset(statement);
    if (SQLITE_OK != result) {
        return result;
    }
    return sqlite3_clear_bindings(statement);
}

extern "C" int sqlite3_reset_and_clear_bindings(sqlite3_stmt* statement) {
    auto const result = sqlite3_reset(statement);
    if (SQLITE_OK != result) {
        return result;
    }
    return sqlite3_clear_bindings(statement);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_softHeapLimit64(
    JNIEnv* env,
    jobject obj
) {
    return sqlite3_soft_heap_limit64(-1);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_sql(
    JNIEnv* env,
    jobject clazz,
    jlong jstatement
) {
    auto s = sqlite3_sql(reinterpret_cast<sqlite3_stmt*>(jstatement));
    return s != nullptr ? env->NewStringUTF(s) : nullptr;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_step(
    JNIEnv* env,
    jobject obj,
    jlong jstatement
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    return sqlite3_step(statement);
}

namespace {
    constexpr size_t CURSOR_WINDOW_HEADER_SIZE = 2 * sizeof(int32_t);
    constexpr size_t CURSOR_WINDOW_SLOT_SIZE = 1 + sizeof(int64_t);
    // maxRows may be INT_MAX. Reserve only a bounded fixed-metadata prefix and grow payloads normally.
    constexpr size_t CURSOR_WINDOW_MAX_INITIAL_RESERVE_SIZE = 128 * 1024;
    constexpr size_t CURSOR_WINDOW_MAX_INITIAL_ROWS = 4096;

    size_t cursorWindowRowsToReserve(
        int32_t maxRows,
        int columnCount,
        size_t reserveLimit
    ) {
        if (columnCount <= 0) {
            return 0;
        }
        auto const columnCountSize = static_cast<size_t>(columnCount);
        if (columnCountSize >
            (std::numeric_limits<size_t>::max() - sizeof(int32_t)) / CURSOR_WINDOW_SLOT_SIZE) {
            return 0;
        }
        auto const fixedRowSize = columnCountSize * CURSOR_WINDOW_SLOT_SIZE + sizeof(int32_t);
        if (reserveLimit <= CURSOR_WINDOW_HEADER_SIZE) {
            return 0;
        }
        auto const rowsWithinLimit = (reserveLimit - CURSOR_WINDOW_HEADER_SIZE) / fixedRowSize;
        return std::min({
            static_cast<size_t>(maxRows),
            CURSOR_WINDOW_MAX_INITIAL_ROWS,
            rowsWithinLimit
        });
    }

    class CursorWindowBuffer {
    public:
        explicit CursorWindowBuffer(size_t maxSize) : maxSize_(maxSize) {}
        CursorWindowBuffer(const CursorWindowBuffer&) = delete;
        CursorWindowBuffer& operator=(const CursorWindowBuffer&) = delete;

        ~CursorWindowBuffer() {
            sqlite3_free(data_);
        }

        [[nodiscard]] size_t size() const {
            return size_;
        }

        void reserve(size_t capacity) {
            if (capacity > maxSize_) {
                throw std::length_error("Cursor window reserve exceeds its maximum capacity");
            }
            ensureCapacity(capacity);
        }

        size_t appendUninitialised(size_t size) {
            if (size > maxSize_ - size_) {
                throw std::length_error("Cursor window exceeds the maximum Java buffer capacity");
            }
            auto offset = size_;
            resize(size_ + size);
            return offset;
        }

        void appendBytes(const void* bytes, size_t size) {
            if (size == 0) {
                return;
            }
            auto offset = appendUninitialised(size);
            std::memcpy(data_ + offset, bytes, size);
        }

        template<typename T>
        void write(size_t offset, T value) {
            if (offset > size_ || sizeof(T) > size_ - offset) {
                throw std::length_error("Cursor window write exceeds its capacity");
            }
            std::memcpy(data_ + offset, &value, sizeof(T));
        }

        [[nodiscard]] uint8_t* data() const {
            return data_;
        }

        uint8_t* release() {
            auto data = data_;
            data_ = nullptr;
            size_ = 0;
            capacity_ = 0;
            return data;
        }

    private:
        void resize(size_t size) {
            ensureCapacity(size);
            size_ = size;
        }

        void ensureCapacity(size_t required) {
            if (required <= capacity_) {
                return;
            }
            size_t capacity = capacity_ == 0 ? std::min<size_t>(256, maxSize_) : capacity_;
            while (capacity < required) {
                capacity = capacity > maxSize_ / 2 ? maxSize_ : capacity * 2;
                if (capacity < required && capacity == maxSize_) {
                    throw std::length_error("Cursor window exceeds the maximum Java buffer capacity");
                }
            }
            auto data = reinterpret_cast<uint8_t*>(sqlite3_realloc64(data_, capacity));
            if (data == nullptr) {
                throw std::bad_alloc();
            }
            data_ = data;
            capacity_ = capacity;
        }

        uint8_t* data_ = nullptr;
        size_t size_ = 0;
        size_t capacity_ = 0;
        size_t maxSize_;
    };

    template<typename T>
    void writeSlot(CursorWindowBuffer& buffer, size_t slotOffset, uint8_t type, T value) {
        buffer.write<uint8_t>(slotOffset, type);
        buffer.write<T>(slotOffset + 1, value);
    }

    void writeVariableSlot(
        CursorWindowBuffer& buffer,
        sqlite3_stmt* statement,
        size_t slotOffset,
        int type,
        const uint8_t* value,
        int length
    ) {
        if (value == nullptr && sqlite3_errcode(sqlite3_db_handle(statement)) == SQLITE_NOMEM) {
            throw std::bad_alloc();
        }
        auto payloadOffset = buffer.size();
        buffer.appendBytes(value, static_cast<size_t>(length));
        buffer.write<uint8_t>(slotOffset, static_cast<uint8_t>(type));
        buffer.write<int32_t>(slotOffset + 1, length);
        buffer.write<int32_t>(slotOffset + 1 + sizeof(int32_t), static_cast<int32_t>(payloadOffset));
    }

    void writeColumnSlot(
        CursorWindowBuffer& buffer,
        sqlite3_stmt* statement,
        int column,
        size_t slotOffset
    ) {
        auto type = sqlite3_column_type(statement, column);
        switch (type) {
            case SQLITE_INTEGER:
                writeSlot<int64_t>(
                    buffer,
                    slotOffset,
                    static_cast<uint8_t>(type),
                    sqlite3_column_int64(statement, column)
                );
                break;
            case SQLITE_FLOAT:
                writeSlot<double>(
                    buffer,
                    slotOffset,
                    static_cast<uint8_t>(type),
                    sqlite3_column_double(statement, column)
                );
                break;
            case SQLITE_TEXT:
            case SQLITE_BLOB: {
                auto value = type == SQLITE_TEXT
                    ? sqlite3_column_text(statement, column)
                    : static_cast<const uint8_t*>(sqlite3_column_blob(statement, column));
                auto length = sqlite3_column_bytes(statement, column);
                writeVariableSlot(
                    buffer,
                    statement,
                    slotOffset,
                    type,
                    value,
                    length
                );
                break;
            }
            default:
                writeSlot<int64_t>(
                    buffer,
                    slotOffset,
                    static_cast<uint8_t>(type),
                    static_cast<int64_t>(0)
                );
                break;
        }
    }

    size_t cursorRowSize(sqlite3_stmt* statement, int columnCount) {
        auto size = static_cast<size_t>(columnCount) * CURSOR_WINDOW_SLOT_SIZE;
        for (int column = 0; column < columnCount; ++column) {
            auto type = sqlite3_column_type(statement, column);
            if (type != SQLITE_TEXT && type != SQLITE_BLOB) {
                continue;
            }
            auto value = type == SQLITE_TEXT
                ? sqlite3_column_text(statement, column)
                : static_cast<const uint8_t*>(sqlite3_column_blob(statement, column));
            auto length = sqlite3_column_bytes(statement, column);
            if (value == nullptr && sqlite3_errcode(sqlite3_db_handle(statement)) == SQLITE_NOMEM) {
                throw std::bad_alloc();
            }
            if (size > static_cast<size_t>(INT32_MAX) ||
                static_cast<size_t>(length) > static_cast<size_t>(INT32_MAX) - size) {
                throw std::length_error("Cursor row exceeds the maximum Java buffer capacity");
            }
            size += static_cast<size_t>(length);
        }
        return size;
    }

    enum class AppendCursorRowResult {
        APPENDED,
        FULL,
        OVERSIZED
    };

    AppendCursorRowResult appendCursorRow(
        CursorWindowBuffer& buffer,
        std::vector<int32_t>& rowOffsets,
        sqlite3_stmt* statement,
        int columnCount,
        size_t maxBytes
    ) {
        auto rowSize = cursorRowSize(statement, columnCount);
        auto finalOffsetsSize = (rowOffsets.size() + 1) * sizeof(int32_t);
        if (rowSize > maxBytes - buffer.size() ||
            finalOffsetsSize > maxBytes - buffer.size() - rowSize) {
            return rowOffsets.empty()
                ? AppendCursorRowResult::OVERSIZED
                : AppendCursorRowResult::FULL;
        }
        auto rowOffset = buffer.appendUninitialised(static_cast<size_t>(columnCount) * CURSOR_WINDOW_SLOT_SIZE);
        rowOffsets.push_back(static_cast<int32_t>(rowOffset));
        for (int column = 0; column < columnCount; ++column) {
            auto slotOffset = rowOffset + static_cast<size_t>(column) * CURSOR_WINDOW_SLOT_SIZE;
            writeColumnSlot(buffer, statement, column, slotOffset);
        }
        return AppendCursorRowResult::APPENDED;
    }

    bool shouldContinueCursorWindowFill(
        int32_t countAllRows,
        bool windowFull,
        size_t storedRows,
        int32_t maxRows
    ) {
        if (countAllRows != 0) {
            return true;
        }
        return !windowFull && storedRows < static_cast<size_t>(maxRows);
    }

    bool shouldStoreCursorRow(
        int64_t rowNo,
        int32_t startRow,
        bool windowFull,
        size_t storedRows,
        int32_t maxRows
    ) {
        return rowNo >= startRow && !windowFull && storedRows < static_cast<size_t>(maxRows);
    }

    constexpr int64_t STEP_FAILED = -1;
    constexpr int32_t NOT_COUNTED = -1;
    constexpr int64_t ALLOCATION_FAILED = -2;
    constexpr int64_t CAPACITY_EXCEEDED = -3;
    constexpr int64_t INTERNAL_FAILURE = -4;
    constexpr int64_t INVALID_ARGUMENT = -5;
    constexpr int64_t ROW_TOO_LARGE = -6;

    struct CursorWindowAllocationRegistry {
        std::mutex mutex;
        std::unordered_map<uint8_t*, int64_t> allocations;
    };

    class DuplicateCursorWindowAllocation final : public std::runtime_error {
    public:
        DuplicateCursorWindowAllocation()
            : std::runtime_error("Cursor window allocation is already registered") {
        }
    };

    CursorWindowAllocationRegistry& cursorWindowAllocationRegistry() {
        static CursorWindowAllocationRegistry registry;
        return registry;
    }

    void registerCursorWindow(uint8_t* pointer, int64_t size) {
        auto& registry = cursorWindowAllocationRegistry();
        std::scoped_lock lock(registry.mutex);
        auto const inserted = registry.allocations.emplace(pointer, size).second;
        if (!inserted) {
            throw DuplicateCursorWindowAllocation();
        }
    }
}

extern "C" uint8_t* selekt_fill_cursor_window(
    sqlite3_stmt* statement,
    int32_t startRow,
    int32_t maxRows,
    int32_t countAllRows,
    int32_t maxBytes,
    int64_t* outSize
) {
    if (outSize == nullptr) {
        return nullptr;
    }
    if (statement == nullptr || startRow < 0 || maxRows <= 0 ||
        maxBytes < static_cast<int32_t>(CURSOR_WINDOW_HEADER_SIZE)) {
        *outSize = INVALID_ARGUMENT;
        return nullptr;
    }
    try {
        auto columnCount = sqlite3_column_count(statement);
        auto const maxSize = static_cast<size_t>(maxBytes);
        auto const bufferRowsToReserve = cursorWindowRowsToReserve(
            maxRows,
            columnCount,
            std::min(maxSize, CURSOR_WINDOW_MAX_INITIAL_RESERVE_SIZE)
        );
        auto const offsetRowsToReserve = cursorWindowRowsToReserve(
            maxRows,
            columnCount,
            maxSize
        );
        CursorWindowBuffer buffer(maxSize);
        auto const slotBytesToReserve =
            bufferRowsToReserve * static_cast<size_t>(columnCount) * CURSOR_WINDOW_SLOT_SIZE;
        auto const offsetBytesToReserve = bufferRowsToReserve * sizeof(int32_t);
        buffer.reserve(CURSOR_WINDOW_HEADER_SIZE + slotBytesToReserve + offsetBytesToReserve);
        buffer.appendUninitialised(CURSOR_WINDOW_HEADER_SIZE);
        std::vector<int32_t> rowOffsets;
        rowOffsets.reserve(offsetRowsToReserve);
        int64_t rowNo = 0;
        int result = SQLITE_DONE;
        bool windowFull = false;
        while (shouldContinueCursorWindowFill(countAllRows, windowFull, rowOffsets.size(), maxRows)) {
            result = sqlite3_step(statement);
            if (result != SQLITE_ROW) {
                break;
            }
            auto currentRow = rowNo++;
            if (!shouldStoreCursorRow(currentRow, startRow, windowFull, rowOffsets.size(), maxRows)) {
                continue;
            }
            switch (appendCursorRow(buffer, rowOffsets, statement, columnCount, static_cast<size_t>(maxBytes))) {
                case AppendCursorRowResult::OVERSIZED:
                    *outSize = ROW_TOO_LARGE;
                    return nullptr;
                case AppendCursorRowResult::FULL:
                    windowFull = true;
                    break;
                case AppendCursorRowResult::APPENDED:
                    break;
            }
        }
        if (result != SQLITE_DONE && result != SQLITE_ROW) {
            *outSize = STEP_FAILED;
            return nullptr;
        }
        if (rowNo > INT32_MAX) {
            *outSize = CAPACITY_EXCEEDED;
            return nullptr;
        }
        auto rowCount = static_cast<int32_t>(rowOffsets.size());
        auto totalCount = countAllRows ? static_cast<int32_t>(rowNo) : NOT_COUNTED;
        buffer.appendBytes(rowOffsets.data(), rowOffsets.size() * sizeof(int32_t));
        buffer.write<int32_t>(0, rowCount);
        buffer.write<int32_t>(sizeof(int32_t), totalCount);
        *outSize = static_cast<int64_t>(buffer.size());
        registerCursorWindow(buffer.data(), *outSize);
        return buffer.release();
    } catch (const std::bad_alloc&) {
        *outSize = ALLOCATION_FAILED;
        return nullptr;
    } catch (const std::length_error&) {
        *outSize = CAPACITY_EXCEEDED;
        return nullptr;
    } catch (...) {
        *outSize = INTERNAL_FAILURE;
        return nullptr;
    }
}

extern "C" int selekt_free_cursor_window(uint8_t* pointer, int64_t size) {
    if (pointer == nullptr || size <= 0) {
        return SQLITE_MISUSE;
    }
    auto& registry = cursorWindowAllocationRegistry();
    {
        std::scoped_lock lock(registry.mutex);
        auto const allocation = registry.allocations.find(pointer);
        if (allocation == registry.allocations.end() || allocation->second != size) {
            return SQLITE_MISUSE;
        }
        registry.allocations.erase(allocation);
    }
    sqlite3_free(pointer);
    return SQLITE_OK;
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_fillCursorWindowNative(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint jstartRow,
    jint jmaxRows,
    jboolean jcountAllRows,
    jint jmaxBytes
) {
    auto statement = reinterpret_cast<sqlite3_stmt*>(jstatement);
    int64_t size = 0;
    auto buffer = selekt_fill_cursor_window(
        statement,
        static_cast<int32_t>(jstartRow),
        static_cast<int32_t>(jmaxRows),
        jcountAllRows == JNI_TRUE ? 1 : 0,
        static_cast<int32_t>(jmaxBytes),
        &size
    );
    if (buffer == nullptr) {
        if (size == ALLOCATION_FAILED) {
            throwOutOfMemoryError(env, "fillCursorWindow");
        } else if (size == CAPACITY_EXCEEDED) {
            throwOutOfMemoryError(env, "Cursor window exceeds the maximum Java buffer capacity");
        } else if (size == INTERNAL_FAILURE) {
            throwIllegalStateException(env, "Unexpected failure while filling cursor window");
        } else if (size == INVALID_ARGUMENT) {
            throwIllegalArgumentException(env, "Cursor window bounds must be valid");
        } else if (size == ROW_TOO_LARGE) {
            throwIllegalStateException(env, "Cursor row exceeds the configured window byte size; use a forward-only cursor");
        }
        return nullptr;
    }
    auto byteBuffer = env->NewDirectByteBuffer(buffer, static_cast<jlong>(size));
    if (byteBuffer == nullptr) {
        selekt_free_cursor_window(buffer, size);
    }
    return byteBuffer;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_freeCursorWindowNative(
    JNIEnv* env,
    [[maybe_unused]] jobject obj,
    jobject jbuffer
) {
    auto pointer = static_cast<uint8_t*>(env->GetDirectBufferAddress(jbuffer));
    auto const size = env->GetDirectBufferCapacity(jbuffer);
    return selekt_free_cursor_window(pointer, size);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_statementBusy(
    JNIEnv* env,
    jobject clazz,
    jlong jstatement
) {
    return sqlite3_stmt_busy(reinterpret_cast<sqlite3_stmt*>(jstatement));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_statementReadOnly(
    JNIEnv* env,
    jobject clazz,
    jlong jstatement
) {
    return sqlite3_stmt_readonly(reinterpret_cast<sqlite3_stmt*>(jstatement));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_statementStatus(
    JNIEnv* env,
    jobject obj,
    jlong jstatement,
    jint op,
    jboolean reset
) {
    return sqlite3_stmt_status(
        reinterpret_cast<sqlite3_stmt*>(jstatement),
        op,
        reset
    );
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_threadsafe(
    JNIEnv* env,
    jobject obj
) {
    return sqlite3_threadsafe();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_totalChanges(
    JNIEnv* env,
    jobject obj,
    jlong jdb
) {
    return sqlite3_total_changes(reinterpret_cast<sqlite3*>(jdb));
}

extern "C" JNIEXPORT void JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_traceV2(
    JNIEnv* env,
    jobject obj,
    jlong jdb,
    jint flag
) {
    sqlite3_trace_v2(
        reinterpret_cast<sqlite3*>(jdb),
        static_cast<unsigned int>(flag),
        [](unsigned trace, void* context, void* p, void* x){
            switch (trace) {
                case SQLITE_TRACE_ROW: LOG_D("ROW: %p", p); break;
                case SQLITE_TRACE_PROFILE: LOG_D("PROFILE: %p %lldns", p, *static_cast<sqlite3_int64*>(x)); break;
                case SQLITE_TRACE_STMT: {
                    // Normalization retains useful SQL structure while replacing literals and bind parameters
                    // with placeholders and removing comments. If normalization fails, do not fall back to raw SQL.
                    auto const normalizedSql = sqlite3_normalized_sql(static_cast<sqlite3_stmt*>(p));
                    if (normalizedSql == nullptr) {
                        LOG_D("STMT: %p <normalized SQL unavailable>", p);
                    } else {
                        LOG_D("STMT: %p %s", p, normalizedSql);
                    }
                    break;
                }
                case SQLITE_TRACE_CLOSE: LOG_D("CLOSE: %p", p); break;
                default: break;
            }
            return 0;
        },
        nullptr
    );
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_transactionState(
    JNIEnv* env,
    jobject obj,
    jlong jdb
) {
    return sqlite3_txn_state(reinterpret_cast<sqlite3*>(jdb), nullptr);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_valueDup(
    JNIEnv* env,
    jobject obj,
    jlong jvalue
) {
    return reinterpret_cast<jlong>(sqlite3_value_dup(reinterpret_cast<sqlite3_value*>(jvalue)));
}

extern "C" JNIEXPORT void JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_valueFree(
    JNIEnv* env,
    jobject obj,
    jlong jvalue
) {
    sqlite3_value_free(reinterpret_cast<sqlite3_value*>(jvalue));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_valueFromBind(
    JNIEnv* env,
    jobject obj,
    jlong jvalue
) {
    return sqlite3_value_frombind(reinterpret_cast<sqlite3_value*>(jvalue));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_walAutoCheckpoint(
    JNIEnv* env,
    jobject obj,
    jlong jdb,
    jint pages
) {
    return sqlite3_wal_autocheckpoint(reinterpret_cast<sqlite3*>(jdb), pages);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_walCheckpointV2(
    JNIEnv* env,
    jobject obj,
    jlong jdb,
    jstring jname,
    jint mode
) {
    if (env->IsSameObject(jname, nullptr)) {
        return sqlite3_wal_checkpoint_v2(reinterpret_cast<sqlite3*>(jdb), nullptr, mode, nullptr, nullptr);
    }
    auto name = getNativeCString(env, jname);
    if (name == nullptr) {
        return SQLITE_NOMEM;
    }
    auto result = sqlite3_wal_checkpoint_v2(
        reinterpret_cast<sqlite3*>(jdb),
        name.get(),
        mode,
        nullptr,
        nullptr
    );
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_bloomberg_selekt_ExternalSQLite_nativeInit(
    JNIEnv* env,
    jobject obj,
    jlong jSoftHeapLimit
) {
    const auto result = sqlite3_initialize();
    if (result != SQLITE_OK) {
        char message[64];
        std::snprintf(message, sizeof(message), "sqlite3_initialize failed: %d", result);
        throwIllegalStateException(env, message);
        return;
    }
#ifdef VEC1_STATIC
    std::call_once(vec1AutoExtensionOnce, [] {
        vec1AutoExtensionResult = sqlite3_vec1_extra_init(nullptr);
    });
    if (vec1AutoExtensionResult != SQLITE_OK) {
        throwIllegalStateException(env, "sqlite3_vec1_extra_init failed");
        return;
    }
#endif
    sqlite3_soft_heap_limit64(jSoftHeapLimit);
    LOG_D("SQLite3 has soft heap limit %llu bytes.", sqlite3_soft_heap_limit64(-1));
    LOG_D("SQLite3 has hard heap limit %llu bytes.", sqlite3_hard_heap_limit64(-1));
}

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wunused-parameter"
JNIEXPORT jint
JNI_OnLoad(
    JavaVM* vm,
    void* reserved
) {
#pragma clang diagnostic pop
    JNIEnv* env;
    if (vm->GetEnv((void**) &env, JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    if (!initThrowableClasses(env)) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}

JNIEXPORT void
JNI_OnUnload(
    JavaVM* vm,
    [[maybe_unused]] void* reserved
) {
    JNIEnv* env = nullptr;
    void* envVoid = nullptr;
    if (vm->GetEnv(&envVoid, JNI_VERSION_1_6) != JNI_OK) {
        return;
    }
    env = static_cast<JNIEnv*>(envVoid);
    auto& classes = throwableClasses();
    auto deleteIfNonNull = [&](jclass& ref) {
        if (ref != nullptr) {
            env->DeleteGlobalRef(ref);
            ref = nullptr;
        }
    };
    deleteIfNonNull(classes.illegalArgumentException);
    deleteIfNonNull(classes.illegalStateException);
    deleteIfNonNull(classes.indexOutOfBoundsException);
    deleteIfNonNull(classes.outOfMemoryError);
}
