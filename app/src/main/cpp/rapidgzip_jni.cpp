#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <exception>
#include <limits>
#include <memory>
#include <new>
#include <string>
#include <vector>

#include <filereader/Standard.hpp>
#include <rapidgzip/ParallelGzipReader.hpp>
#include <rapidgzip/rapidgzip.hpp>

namespace {

using ParallelReader = rapidgzip::ParallelGzipReader<>;

struct ReaderHandle {
    explicit ReaderHandle(std::unique_ptr<ParallelReader> value)
        : reader(std::move(value)) {}

    std::unique_ptr<ParallelReader> reader;
    std::vector<char> transferBuffer;
};

void throwJavaException(JNIEnv* env, const char* className, const std::string& message) {
    jclass exceptionClass = env->FindClass(className);
    if (exceptionClass != nullptr) {
        env->ThrowNew(exceptionClass, message.c_str());
    }
}

void throwIOException(JNIEnv* env, const std::string& message) {
    throwJavaException(env, "java/io/IOException", message);
}

ReaderHandle* fromHandle(jlong handle) {
    return reinterpret_cast<ReaderHandle*>(static_cast<uintptr_t>(handle));
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_codex_quicktestzstd_RapidGzipInputStream_nativeOpen(
        JNIEnv* env,
        jclass,
        jint fileDescriptor,
        jint workerThreads,
        jlong chunkSizeBytes) {
    try {
        if (fileDescriptor < 0) {
            throw std::invalid_argument("invalid gzip file descriptor");
        }
        if (workerThreads < 0) {
            throw std::invalid_argument("gzip worker count must be zero or positive");
        }

        constexpr uint64_t MINIMUM_CHUNK_SIZE = 8U * 1024U;
        const auto requestedChunkSize = static_cast<uint64_t>(
                std::max<jlong>(chunkSizeBytes, static_cast<jlong>(MINIMUM_CHUNK_SIZE)));
        auto fileReader = std::make_unique<rapidgzip::StandardFileReader>(fileDescriptor);
        auto reader = std::make_unique<ParallelReader>(
                std::move(fileReader),
                static_cast<size_t>(workerThreads),
                requestedChunkSize);
        reader->setCRC32Enabled(true);
        auto* handle = new ReaderHandle(std::move(reader));
        return static_cast<jlong>(reinterpret_cast<uintptr_t>(handle));
    } catch (const std::exception& error) {
        throwIOException(env, std::string("rapidgzip open failed: ") + error.what());
    } catch (...) {
        throwIOException(env, "rapidgzip open failed with an unknown native error");
    }
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_codex_quicktestzstd_RapidGzipInputStream_nativeRead(
        JNIEnv* env,
        jclass,
        jlong nativeHandle,
        jbyteArray destination,
        jint offset,
        jint length) {
    auto* handle = fromHandle(nativeHandle);
    if (handle == nullptr || handle->reader == nullptr) {
        throwIOException(env, "rapidgzip stream is closed");
        return -1;
    }
    if (destination == nullptr) {
        throwJavaException(env, "java/lang/NullPointerException", "destination");
        return -1;
    }

    const jsize capacity = env->GetArrayLength(destination);
    if (offset < 0 || length < 0 || offset > capacity - length) {
        throwJavaException(env, "java/lang/IndexOutOfBoundsException", "invalid read range");
        return -1;
    }
    if (length == 0) {
        return 0;
    }

    try {
        handle->transferBuffer.resize(static_cast<size_t>(length));
        const size_t bytesRead = handle->reader->read(
                handle->transferBuffer.data(), static_cast<size_t>(length));
        if (bytesRead == 0) {
            return -1;
        }
        if (bytesRead > static_cast<size_t>(std::numeric_limits<jint>::max())) {
            throw std::overflow_error("native read result exceeds Java integer range");
        }
        env->SetByteArrayRegion(
                destination,
                offset,
                static_cast<jsize>(bytesRead),
                reinterpret_cast<const jbyte*>(handle->transferBuffer.data()));
        if (env->ExceptionCheck()) {
            return -1;
        }
        return static_cast<jint>(bytesRead);
    } catch (const std::exception& error) {
        throwIOException(env, std::string("rapidgzip read failed: ") + error.what());
    } catch (...) {
        throwIOException(env, "rapidgzip read failed with an unknown native error");
    }
    return -1;
}

extern "C" JNIEXPORT void JNICALL
Java_com_codex_quicktestzstd_RapidGzipInputStream_nativeClose(
        JNIEnv*,
        jclass,
        jlong nativeHandle) {
    delete fromHandle(nativeHandle);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_codex_quicktestzstd_RapidGzipInputStream_nativeVersion(
        JNIEnv* env,
        jclass) {
    return env->NewStringUTF(rapidgzip::VERSION_STRING.c_str());
}
