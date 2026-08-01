package com.codex.quicktestzstd;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import de.robv.android.xposed.XposedBridge;

/** Shared compression implementation for saved logs and POCO trace rotation. */
final class CompressionEngine {
    static final String PREF_ZSTD = "quicktest_log_save_zstd";
    static final String PREF_GZIP_LEVEL = "quicktest_log_gzip_level";
    static final String PREF_GZIP_THREADS = "quicktest_log_gzip_threads";
    static final String PREF_RAPIDGZIP_THREADS = "quicktest_log_rapidgzip_threads";
    static final String PREF_ZSTD_LEVEL = "quicktest_log_zstd_level";
    static final String PREF_ZSTD_THREADS = "quicktest_log_zstd_threads";
    static final String PREFS_SUFFIX = "_preferences";

    static final int DEFAULT_GZIP_LEVEL = 6;
    static final int DEFAULT_ZSTD_LEVEL = 3;
    private static final int BUFFER_SIZE = 128 * 1024;
    private static final int PARALLEL_CHUNK_SIZE = 4 * 1024 * 1024;
    private static final String MODULE_PACKAGE = "com.codex.quicktestzstd";
    private static final String ZSTD_LIBRARY = "libzstd-jni-1.5.7-11.so";

    private static volatile boolean nativeZstdLoaded;
    private static volatile String moduleApkPath;

    enum Format {
        GZIP("gzip", ".gz"),
        ZSTD("zstd", ".zst");

        final String label;
        final String extension;

        Format(String label, String extension) {
            this.label = label;
            this.extension = extension;
        }
    }

    static final class Settings {
        final Format format;
        final int gzipLevel;
        final int gzipThreads;
        final int zstdLevel;
        final int zstdThreads;

        Settings(
                Format format,
                int gzipLevel,
                int gzipThreads,
                int zstdLevel,
                int zstdThreads) {
            this.format = format;
            this.gzipLevel = gzipLevel;
            this.gzipThreads = gzipThreads;
            this.zstdLevel = zstdLevel;
            this.zstdThreads = zstdThreads;
        }

        static Settings read(Context context) {
            SharedPreferences preferences = context.getSharedPreferences(
                    context.getPackageName() + PREFS_SUFFIX,
                    Context.MODE_PRIVATE);
            boolean zstd = preferences.getBoolean(PREF_ZSTD, false);
            int gzipLevel = readInt(
                    preferences, PREF_GZIP_LEVEL, DEFAULT_GZIP_LEVEL, 1, 9);
            int gzipThreads = readThreads(preferences, PREF_GZIP_THREADS);
            int zstdLevel = readInt(
                    preferences, PREF_ZSTD_LEVEL, DEFAULT_ZSTD_LEVEL, -5, 22);
            int zstdThreads = readThreads(preferences, PREF_ZSTD_THREADS);
            return new Settings(
                    zstd ? Format.ZSTD : Format.GZIP,
                    gzipLevel,
                    gzipThreads,
                    zstdLevel,
                    zstdThreads);
        }

        boolean replacesNativeGzip() {
            return format == Format.ZSTD
                    || gzipLevel != DEFAULT_GZIP_LEVEL
                    || gzipThreads > 1;
        }

        int threads() {
            return format == Format.ZSTD ? zstdThreads : gzipThreads;
        }

        int level() {
            return format == Format.ZSTD ? zstdLevel : gzipLevel;
        }

        private static int readInt(
                SharedPreferences preferences,
                String key,
                int defaultValue,
                int minimum,
                int maximum) {
            String text = preferences.getString(key, Integer.toString(defaultValue));
            try {
                return Math.max(minimum, Math.min(maximum, Integer.parseInt(text)));
            } catch (Throwable ignored) {
                return defaultValue;
            }
        }

        private static int readThreads(SharedPreferences preferences, String key) {
            String text = preferences.getString(key, "1");
            if ("auto".equals(text)) {
                return Math.max(
                        2,
                        Math.min(8, Runtime.getRuntime().availableProcessors()));
            }
            try {
                return Math.max(1, Math.min(8, Integer.parseInt(text)));
            } catch (Throwable ignored) {
                return 1;
            }
        }
    }

    interface ProgressSink {
        void onProgress(String format, long completedBytes, long totalBytes, long elapsedNanos);
    }

    static final class Result {
        final long inputBytes;
        final long outputBytes;
        final long elapsedNanos;
        final boolean nativeZstd;

        Result(long inputBytes, long outputBytes, long elapsedNanos, boolean nativeZstd) {
            this.inputBytes = inputBytes;
            this.outputBytes = outputBytes;
            this.elapsedNanos = elapsedNanos;
            this.nativeZstd = nativeZstd;
        }
    }

    private static final class CountingOutputStream extends OutputStream {
        final OutputStream delegate;
        long count;

        CountingOutputStream(OutputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public void write(int value) throws IOException {
            delegate.write(value);
            count++;
        }

        @Override
        public void write(byte[] buffer, int offset, int length) throws IOException {
            delegate.write(buffer, offset, length);
            count += length;
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }

    private static final class LevelGzipOutputStream extends GZIPOutputStream {
        LevelGzipOutputStream(OutputStream output, int level) throws IOException {
            super(output, BUFFER_SIZE);
            def.setLevel(level);
        }
    }

    private static final class CompressedChunk {
        final byte[] compressed;
        final int inputLength;

        CompressedChunk(byte[] compressed, int inputLength) {
            this.compressed = compressed;
            this.inputLength = inputLength;
        }
    }

    private CompressionEngine() {
    }

    static void setModuleApkPath(String path) {
        moduleApkPath = path;
    }

    /** Zero selects rapidgzip's automatic core count. */
    static int readRapidGzipThreads(Context context) {
        if (context == null) {
            return 0;
        }
        SharedPreferences preferences = context.getSharedPreferences(
                context.getPackageName() + PREFS_SUFFIX,
                Context.MODE_PRIVATE);
        String text = preferences.getString(PREF_RAPIDGZIP_THREADS, "auto");
        if ("auto".equals(text)) {
            return 0;
        }
        try {
            return Math.max(1, Math.min(8, Integer.parseInt(text)));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    static Result compress(
            Context context,
            InputStream input,
            long totalBytes,
            OutputStream target,
            Settings settings,
            ProgressSink progress) throws IOException {
        long started = System.nanoTime();
        CountingOutputStream counted = new CountingOutputStream(target);
        long inputBytes;
        boolean usedNativeZstd = false;
        if (progress != null) {
            progress.onProgress(settings.format.label, 0L, totalBytes, 0L);
        }
        if (settings.format == Format.ZSTD) {
            try {
                ensureNativeZstdLoaded(context);
                inputBytes = writeNativeZstd(
                        input,
                        counted,
                        totalBytes,
                        settings.zstdLevel,
                        settings.zstdThreads,
                        progress,
                        started);
                usedNativeZstd = true;
            } catch (NativeZstdUnavailable unavailable) {
                XposedBridge.log(
                        "QuickTest Log Zstd: native encoder unavailable, using "
                                + "parallel Airlift frames: " + unavailable.getCause());
                inputBytes = writeAirliftZstd(
                        input,
                        counted,
                        totalBytes,
                        settings.zstdThreads,
                        progress,
                        started);
            }
        } else if (settings.gzipThreads > 1) {
            inputBytes = writeParallelGzip(
                    input,
                    counted,
                    totalBytes,
                    settings.gzipLevel,
                    settings.gzipThreads,
                    progress,
                    started);
        } else {
            inputBytes = writeSingleGzip(
                    input,
                    counted,
                    totalBytes,
                    settings.gzipLevel,
                    progress,
                    started);
        }
        long elapsed = System.nanoTime() - started;
        if (progress != null) {
            progress.onProgress(
                    settings.format.label,
                    inputBytes,
                    totalBytes > 0L ? totalBytes : inputBytes,
                    elapsed);
        }
        return new Result(inputBytes, counted.count, elapsed, usedNativeZstd);
    }

    static InputStream openZstdInputStream(
            Context context, InputStream source) throws IOException {
        try {
            ensureNativeZstdLoaded(context);
            return new com.github.luben.zstd.ZstdInputStream(source);
        } catch (NativeZstdUnavailable unavailable) {
            XposedBridge.log(
                    "QuickTest Log Zstd: native decoder unavailable, using "
                            + "Airlift fallback: " + unavailable.getCause());
            return new io.airlift.compress.zstd.ZstdInputStream(source);
        }
    }

    static Result compressFile(
            Context context,
            File source,
            File destination,
            Settings settings,
            ProgressSink progress) throws IOException {
        File temporary = new File(destination.getPath() + ".part");
        if (temporary.exists() && !temporary.delete()) {
            throw new IOException("delete stale temporary file failed: " + temporary);
        }

        InputStream input = null;
        OutputStream output = null;
        boolean committed = false;
        try {
            input = new FileInputStream(source);
            PushbackInputStream probe = new PushbackInputStream(input, 2);
            input = probe;
            int first = probe.read();
            int second = first < 0 ? -1 : probe.read();
            if (first >= 0) {
                if (second >= 0) {
                    probe.unread(new byte[] {(byte) first, (byte) second});
                } else {
                    probe.unread(first);
                }
            }
            boolean gzipSource = first == 0x1f && second == 0x8b;
            if (gzipSource) {
                input = new GZIPInputStream(probe, BUFFER_SIZE);
            }
            output = new FileOutputStream(temporary, false);
            Result result = compress(
                    context,
                    input,
                    gzipSource ? -1L : source.length(),
                    output,
                    settings,
                    progress);
            output.close();
            output = null;
            input.close();
            input = null;

            if (destination.exists() && !destination.delete()) {
                throw new IOException("delete previous archive failed: " + destination);
            }
            if (!temporary.renameTo(destination)) {
                throw new IOException("commit archive failed: " + destination);
            }
            committed = true;
            if (!source.equals(destination) && source.exists() && !source.delete()) {
                XposedBridge.log(
                        "QuickTest Log Zstd: source cleanup deferred: " + source);
            }
            return result;
        } finally {
            closeQuietly(output);
            closeQuietly(input);
            if (!committed && temporary.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temporary.delete();
            }
        }
    }

    private static long writeNativeZstd(
            InputStream input,
            OutputStream output,
            long totalBytes,
            int level,
            int threads,
            ProgressSink progress,
            long started) throws IOException, NativeZstdUnavailable {
        if (threads > 1) {
            try {
                return writeParallel(
                        input,
                        output,
                        totalBytes,
                        threads,
                        "zstd",
                        progress,
                        started,
                        new ChunkEncoder() {
                            @Override
                            public byte[] encode(byte[] inputBytes) throws IOException {
                                com.github.luben.zstd.ZstdCompressCtx context =
                                        new com.github.luben.zstd.ZstdCompressCtx();
                                try {
                                    context.setLevel(level);
                                    context.setChecksum(true);
                                    context.setContentSize(true);
                                    return context.compress(inputBytes);
                                } catch (Throwable failure) {
                                    throw new IOException(
                                            "native zstd frame compression failed",
                                            failure);
                                } finally {
                                    context.close();
                                }
                            }
                        });
            } catch (IOException failure) {
                throw failure;
            } catch (Throwable failure) {
                throw new NativeZstdUnavailable(failure);
            }
        }
        com.github.luben.zstd.ZstdOutputStream zstd;
        try {
            zstd = new com.github.luben.zstd.ZstdOutputStream(output, level);
            zstd.setChecksum(true);
        } catch (Throwable failure) {
            throw new NativeZstdUnavailable(failure);
        }
        return copy(input, zstd, totalBytes, "zstd", progress, started, true);
    }

    private static long writeAirliftZstd(
            InputStream input,
            OutputStream output,
            long totalBytes,
            int threads,
            ProgressSink progress,
            long started) throws IOException {
        if (threads <= 1) {
            io.airlift.compress.zstd.ZstdOutputStream zstd =
                    new io.airlift.compress.zstd.ZstdOutputStream(output);
            return copy(input, zstd, totalBytes, "zstd", progress, started, true);
        }
        return writeParallel(
                input,
                output,
                totalBytes,
                threads,
                "zstd",
                progress,
                started,
                new ChunkEncoder() {
                    @Override
                    public byte[] encode(byte[] inputBytes) throws IOException {
                        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                        io.airlift.compress.zstd.ZstdOutputStream zstd =
                                new io.airlift.compress.zstd.ZstdOutputStream(bytes);
                        zstd.write(inputBytes);
                        zstd.close();
                        return bytes.toByteArray();
                    }
                });
    }

    private static long writeSingleGzip(
            InputStream input,
            OutputStream output,
            long totalBytes,
            int level,
            ProgressSink progress,
            long started) throws IOException {
        LevelGzipOutputStream gzip = new LevelGzipOutputStream(output, level);
        return copy(input, gzip, totalBytes, "gzip", progress, started, true);
    }

    private static long writeParallelGzip(
            InputStream input,
            OutputStream output,
            long totalBytes,
            final int level,
            int threads,
            ProgressSink progress,
            long started) throws IOException {
        return writeParallel(
                input,
                output,
                totalBytes,
                threads,
                "gzip",
                progress,
                started,
                new ChunkEncoder() {
                    @Override
                    public byte[] encode(byte[] inputBytes) throws IOException {
                        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                        LevelGzipOutputStream gzip =
                                new LevelGzipOutputStream(bytes, level);
                        gzip.write(inputBytes);
                        gzip.close();
                        return bytes.toByteArray();
                    }
                });
    }

    private interface ChunkEncoder {
        byte[] encode(byte[] inputBytes) throws IOException;
    }

    private static long writeParallel(
            final InputStream input,
            final OutputStream output,
            final long totalBytes,
            int threads,
            final String format,
            final ProgressSink progress,
            final long started,
            final ChunkEncoder encoder) throws IOException {
        final AtomicInteger threadNumber = new AtomicInteger();
        final AtomicInteger activeWorkers = new AtomicInteger();
        final AtomicInteger peakWorkers = new AtomicInteger();
        final AtomicInteger completedChunks = new AtomicInteger();
        ExecutorService executor = Executors.newFixedThreadPool(
                threads,
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable runnable) {
                        Thread thread = new Thread(
                                runnable,
                                "QuickTest-" + format + "-"
                                        + threadNumber.incrementAndGet());
                        thread.setDaemon(true);
                        return thread;
                    }
                });
        ArrayDeque<Future<CompressedChunk>> pending =
                new ArrayDeque<Future<CompressedChunk>>();
        long completed = 0L;
        int window = Math.max(2, threads + 1);
        try {
            while (true) {
                byte[] chunk = readChunk(input, PARALLEL_CHUNK_SIZE);
                if (chunk == null) {
                    break;
                }
                final byte[] submitted = chunk;
                pending.add(executor.submit(new Callable<CompressedChunk>() {
                    @Override
                    public CompressedChunk call() throws Exception {
                        int active = activeWorkers.incrementAndGet();
                        updateMaximum(peakWorkers, active);
                        try {
                            return new CompressedChunk(
                                    encoder.encode(submitted),
                                    submitted.length);
                        } finally {
                            completedChunks.incrementAndGet();
                            activeWorkers.decrementAndGet();
                        }
                    }
                }));
                if (pending.size() >= window) {
                    completed += writeCompletedChunk(
                            pending.removeFirst(),
                            output,
                            format,
                            totalBytes,
                            completed,
                            progress,
                            started);
                }
            }
            while (!pending.isEmpty()) {
                completed += writeCompletedChunk(
                        pending.removeFirst(),
                        output,
                        format,
                        totalBytes,
                        completed,
                        progress,
                        started);
            }
            output.flush();
            input.close();
            XposedBridge.log(
                    "QuickTest Log Zstd: parallel " + format
                            + " finished; requestedWorkers=" + threads
                            + "; peakWorkers=" + peakWorkers.get()
                            + "; chunks=" + completedChunks.get()
                            + "; chunkBytes=" + PARALLEL_CHUNK_SIZE);
            return completed;
        } finally {
            executor.shutdownNow();
        }
    }

    private static void updateMaximum(AtomicInteger maximum, int candidate) {
        int previous;
        do {
            previous = maximum.get();
            if (candidate <= previous) {
                return;
            }
        } while (!maximum.compareAndSet(previous, candidate));
    }

    private static long writeCompletedChunk(
            Future<CompressedChunk> future,
            OutputStream output,
            String format,
            long totalBytes,
            long completedBefore,
            ProgressSink progress,
            long started) throws IOException {
        try {
            CompressedChunk chunk = future.get();
            output.write(chunk.compressed);
            if (progress != null) {
                progress.onProgress(
                        format,
                        completedBefore + chunk.inputLength,
                        totalBytes,
                        System.nanoTime() - started);
            }
            return chunk.inputLength;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("parallel compression interrupted", interrupted);
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new IOException("parallel compression failed", cause);
        }
    }

    private static long copy(
            InputStream input,
            OutputStream encoded,
            long totalBytes,
            String format,
            ProgressSink progress,
            long started,
            boolean closeEncoder) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        long completed = 0L;
        long lastReport = 0L;
        try {
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (count == 0) {
                    continue;
                }
                encoded.write(buffer, 0, count);
                completed += count;
                long now = System.nanoTime();
                if (progress != null && now - lastReport >= 250_000_000L) {
                    progress.onProgress(
                            format, completed, totalBytes, now - started);
                    lastReport = now;
                }
            }
            if (closeEncoder) {
                encoded.close();
            } else {
                encoded.flush();
            }
            input.close();
            return completed;
        } finally {
            if (closeEncoder) {
                closeQuietly(encoded);
            }
        }
    }

    private static byte[] readChunk(InputStream input, int maximum) throws IOException {
        byte[] buffer = new byte[maximum];
        int count = 0;
        while (count < maximum) {
            int read = input.read(buffer, count, maximum - count);
            if (read < 0) {
                break;
            }
            if (read > 0) {
                count += read;
            }
        }
        if (count == 0) {
            return null;
        }
        if (count == buffer.length) {
            return buffer;
        }
        byte[] exact = new byte[count];
        System.arraycopy(buffer, 0, exact, 0, count);
        return exact;
    }

    private static synchronized void ensureNativeZstdLoaded(Context context)
            throws NativeZstdUnavailable {
        if (nativeZstdLoaded) {
            return;
        }
        try {
            File library;
            String apk = moduleApkPath;
            if (apk != null && Build.SUPPORTED_ABIS.length > 0) {
                String abi = Build.SUPPORTED_ABIS[0];
                String extractedAbi = "arm64-v8a".equals(abi)
                        ? "arm64"
                        : ("armeabi-v7a".equals(abi) ? "arm" : abi);
                library = new File(
                        new File(apk).getParentFile(),
                        "lib/" + extractedAbi + "/" + ZSTD_LIBRARY);
            } else {
                Context moduleContext = context.createPackageContext(
                        MODULE_PACKAGE,
                        Context.CONTEXT_INCLUDE_CODE
                                | Context.CONTEXT_IGNORE_SECURITY);
                library = new File(
                        moduleContext.getApplicationInfo().nativeLibraryDir,
                        ZSTD_LIBRARY);
            }
            System.load(library.getAbsolutePath());
            com.github.luben.zstd.util.Native.assumeLoaded();
            nativeZstdLoaded = true;
            XposedBridge.log(
                    "QuickTest Log Zstd: native encoder loaded from " + library);
        } catch (Throwable failure) {
            throw new NativeZstdUnavailable(failure);
        }
    }

    private static final class NativeZstdUnavailable extends Exception {
        private static final long serialVersionUID = 1L;

        NativeZstdUnavailable(Throwable cause) {
            super(cause);
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Throwable ignored) {
                // Cleanup only.
            }
        }
    }
}
