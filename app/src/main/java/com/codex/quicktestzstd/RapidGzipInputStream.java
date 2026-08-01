package com.codex.quicktestzstd;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;

/** InputStream backed by rapidgzip's parallel random-access decoder. */
final class RapidGzipInputStream extends InputStream {
    private static final String MODULE_PACKAGE = "com.codex.quicktestzstd";
    private static final String LIBRARY_NAME = "librapidgzip_jni.so";
    private static final long CHUNK_SIZE_BYTES = 4L * 1024L * 1024L;
    private static final int NO_PREFETCH = -2;

    private static volatile boolean nativeLoaded;
    private static volatile String loadedVersion;

    private long nativeHandle;
    private int prefetched = NO_PREFETCH;
    private boolean endOfStream;

    private RapidGzipInputStream(long nativeHandle) {
        this.nativeHandle = nativeHandle;
    }

    static RapidGzipInputStream open(
            Context context,
            String moduleApkPath,
            int fileDescriptor,
            int workerThreads) throws IOException {
        ensureNativeLoaded(context, moduleApkPath);
        long handle = nativeOpen(
                fileDescriptor,
                Math.max(0, workerThreads),
                CHUNK_SIZE_BYTES);
        if (handle == 0L) {
            throw new IOException("rapidgzip returned an empty native handle");
        }

        RapidGzipInputStream stream = new RapidGzipInputStream(handle);
        boolean ready = false;
        try {
            byte[] first = new byte[1];
            int count = nativeRead(handle, first, 0, 1);
            if (count < 0) {
                stream.endOfStream = true;
            } else if (count == 1) {
                stream.prefetched = first[0] & 0xff;
            } else {
                throw new IOException("rapidgzip returned an invalid warm-up length: " + count);
            }
            ready = true;
            return stream;
        } finally {
            if (!ready) {
                stream.close();
            }
        }
    }

    static String version() {
        String version = loadedVersion;
        return version == null ? "not loaded" : version;
    }

    @Override
    public synchronized int read() throws IOException {
        ensureOpen();
        if (prefetched != NO_PREFETCH) {
            int value = prefetched;
            prefetched = NO_PREFETCH;
            return value;
        }
        if (endOfStream) {
            return -1;
        }
        byte[] one = new byte[1];
        int count = nativeRead(nativeHandle, one, 0, 1);
        if (count < 0) {
            endOfStream = true;
            return -1;
        }
        return one[0] & 0xff;
    }

    @Override
    public synchronized int read(byte[] buffer, int offset, int length) throws IOException {
        ensureOpen();
        if (buffer == null) {
            throw new NullPointerException("buffer");
        }
        if (offset < 0 || length < 0 || offset > buffer.length - length) {
            throw new IndexOutOfBoundsException();
        }
        if (length == 0) {
            return 0;
        }
        if (prefetched != NO_PREFETCH) {
            buffer[offset] = (byte) prefetched;
            prefetched = NO_PREFETCH;
            if (length == 1) {
                return 1;
            }
            int tail = nativeRead(nativeHandle, buffer, offset + 1, length - 1);
            if (tail < 0) {
                endOfStream = true;
                return 1;
            }
            return tail + 1;
        }
        if (endOfStream) {
            return -1;
        }
        int count = nativeRead(nativeHandle, buffer, offset, length);
        if (count < 0) {
            endOfStream = true;
        }
        return count;
    }

    @Override
    public synchronized void close() {
        long handle = nativeHandle;
        nativeHandle = 0L;
        prefetched = NO_PREFETCH;
        endOfStream = true;
        if (handle != 0L) {
            nativeClose(handle);
        }
    }

    private void ensureOpen() throws IOException {
        if (nativeHandle == 0L) {
            throw new IOException("rapidgzip stream is closed");
        }
    }

    private static synchronized void ensureNativeLoaded(
            Context context, String moduleApkPath) throws IOException {
        if (nativeLoaded) {
            return;
        }
        try {
            File library;
            if (moduleApkPath != null && Build.SUPPORTED_ABIS.length > 0) {
                String abi = Build.SUPPORTED_ABIS[0];
                String extractedAbi = "arm64-v8a".equals(abi)
                        ? "arm64"
                        : ("armeabi-v7a".equals(abi) ? "arm" : abi);
                library = new File(
                        new File(moduleApkPath).getParentFile(),
                        "lib/" + extractedAbi + "/" + LIBRARY_NAME);
            } else {
                if (context == null) {
                    throw new IOException("target context is unavailable");
                }
                Context moduleContext = context.createPackageContext(
                        MODULE_PACKAGE,
                        Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
                library = new File(
                        moduleContext.getApplicationInfo().nativeLibraryDir,
                        LIBRARY_NAME);
            }
            System.load(library.getAbsolutePath());
            loadedVersion = nativeVersion();
            nativeLoaded = true;
        } catch (IOException error) {
            throw error;
        } catch (Throwable error) {
            throw new IOException("loading rapidgzip JNI failed", error);
        }
    }

    private static native long nativeOpen(
            int fileDescriptor, int workerThreads, long chunkSizeBytes) throws IOException;

    private static native int nativeRead(
            long nativeHandle,
            byte[] destination,
            int offset,
            int length) throws IOException;

    private static native void nativeClose(long nativeHandle);

    private static native String nativeVersion();
}
