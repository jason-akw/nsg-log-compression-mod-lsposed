package com.codex.quicktestzstd;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Adds transparent zstd log reading and an optional zstd-only archive path to
 * QuickTest releases with the Arch logging runtime.
 */
public final class XposedInit
        implements IXposedHookLoadPackage, IXposedHookZygoteInit {
    private static final String TARGET_PACKAGE = "com.qtrun.QuickTest";
    private static final String ARCHIVE_EXTRA = "quicktest_zstd_archive_session";
    private static final String SAVE_TOAST_PATH_EXTRA =
            "quicktest_zstd_save_toast_path";
    private static final int PENDING_INTENT_FLAG_IMMUTABLE = 0x04000000;
    private static final long ARCHIVE_SESSION_MAX_NANOS = 120L * 1000L * 1000L * 1000L;
    private static final ThreadLocal<ArchiveSession> ACTIVE_ARCHIVE =
            new ThreadLocal<ArchiveSession>();
    private static final ThreadLocal<Boolean> INTERNAL_HANDLER_IO =
            new ThreadLocal<Boolean>();
    private static volatile Object logFileHandler;
    private static volatile ArchiveSession crossThreadArchive;
    private static volatile ClassLoader targetClassLoader;
    private static volatile Context targetContext;
    private static volatile Activity foregroundActivity;
    private static volatile Toast compressionProgressToast;
    private static volatile long compressionProgressGeneration;
    private static volatile String traceDataDirectory;
    private static volatile TraceLogObserver traceLogObserver;
    private static volatile boolean traceNativeGzipDisabled;
    private static volatile boolean restartScheduled;
    private static volatile SharedPreferences.OnSharedPreferenceChangeListener
            compressionPreferenceListener;
    private static volatile long traceRotateGeneration;
    private static volatile long automaticLogMonitorGeneration;
    private static volatile long automaticLogMonitorStartedMillis;
    private static volatile long nativeArchiveGuardGeneration;
    private static volatile boolean nativeArchiveGuardInstalled;
    private static final Object TRACE_ROTATE_LOCK = new Object();
    private static final Object AUTOMATIC_LOG_LOCK = new Object();
    private static final Object NATIVE_ARCHIVE_GUARD_LOCK = new Object();
    private static final Object RENAME_HOOK_LOCK = new Object();
    private static final String MODULE_PACKAGE = "com.codex.quicktestzstd";
    private static final String COMPRESSION_PROGRESS_TAG =
            "quicktest_zstd_compression_progress";
    private static volatile boolean nativeGuardLibraryLoaded;
    private static volatile String moduleApkPath;
    private static final Map<String, String> automaticLogPending =
            new HashMap<String, String>();
    private static final Map<String, String> automaticLogCompleted =
            new HashMap<String, String>();
    private static final Set<Class<?>> hookedRenameHandlerClasses =
            new HashSet<Class<?>>();
    private static final Pattern CHANNEL_COMPRESS_PROPERTY = Pattern.compile(
            "(?im)(channels\\.[^\\r\\n=]+\\.compress\\s*=\\s*)"
                    + "(?:true|yes|1)");
    private static final Pattern XML_COMPRESS_ATTRIBUTE = Pattern.compile(
            "(?i)(\\bcompress\\s*=\\s*[\"'])(?:true|yes|1)([\"'])");
    private static final Pattern XML_COMPRESS_PROPERTY = Pattern.compile(
            "(?i)((?:name|key)\\s*=\\s*[\"']compress[\"'][^>]{0,160}"
                    + "(?:value\\s*=\\s*[\"']))(?:true|yes|1)([\"'])");

    private static final class ArchiveSession {
        final String destinationBase;
        final long startedNanos = System.nanoTime();
        final CompressionEngine.Settings settings;
        final CompressionEngine.ProgressSink progress;
        final CountDownLatch finished = new CountDownLatch(1);
        volatile Object handler;
        volatile String sourcePath;
        volatile String stagedSourcePath;
        volatile String finalPath;
        volatile boolean sourceForcedMissing;
        volatile boolean directSaved;
        volatile boolean conversionScheduled;
        volatile boolean asynchronous;
        volatile Throwable failure;

        ArchiveSession(
                String destinationBase,
                Object handler,
                CompressionEngine.Settings settings) {
            this(
                    destinationBase,
                    handler,
                    settings,
                    new ArchiveProgressSink(
                            settings, "Save log / rotate"));
        }

        ArchiveSession(
                String destinationBase,
                Object handler,
                CompressionEngine.Settings settings,
                CompressionEngine.ProgressSink progress) {
            this.destinationBase = destinationBase;
            this.handler = handler;
            this.settings = settings;
            this.progress = progress;
        }
    }

    private static final class PreferenceFields {
        final String key;
        final String title;
        final String summary;

        PreferenceFields(String key, String title, String summary) {
            this.key = key;
            this.title = title;
            this.summary = summary;
        }
    }

    @Override
    public void initZygote(StartupParam startupParam) {
        moduleApkPath = startupParam.modulePath;
        CompressionEngine.setModuleApkPath(startupParam.modulePath);
    }

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) {
            return;
        }

        targetClassLoader = lpparam.classLoader;
        installCompressionActivityHook();
        installReadHook();
        installExperimentSwitchHook(lpparam.classLoader);
        installArchiveHooks(lpparam.classLoader);
        installTraceLoggerHooks(lpparam.classLoader);
        installSaveToastHook();
    }

    private static void installCompressionActivityHook() {
        try {
            XposedHelpers.findAndHookMethod(
                    Activity.class,
                    "onResume",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.thisObject instanceof Activity) {
                                foregroundActivity = (Activity) param.thisObject;
                                targetContext =
                                        ((Activity) param.thisObject)
                                                .getApplicationContext();
                            }
                        }
                    });
            XposedHelpers.findAndHookMethod(
                    Activity.class,
                    "onDestroy",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (foregroundActivity == param.thisObject) {
                                foregroundActivity = null;
                            }
                        }
                    });
        } catch (Throwable failure) {
            XposedBridge.log(
                    "QuickTest Log Zstd: progress activity hook failed: "
                            + failure);
        }
    }

    /**
     * QuickTest copies ContentResolver streams into a socket consumed by its
     * native reader. Decode zstd before that copy and always return probe bytes
     * to the stream so a failed type check never consumes the file header.
     */
    private static void installReadHook() {
        try {
            XposedHelpers.findAndHookMethod(
                    ContentResolver.class,
                    "openInputStream",
                    Uri.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object result = param.getResult();
                            if (!(result instanceof InputStream)
                                    || result instanceof
                                            com.github.luben.zstd.ZstdInputStream
                                    || result instanceof
                                            io.airlift.compress.zstd.ZstdInputStream
                                    || param.args.length == 0
                                    || !(param.args[0] instanceof Uri)) {
                                return;
                            }

                            ContentResolver resolver = (ContentResolver) param.thisObject;
                            Uri uri = (Uri) param.args[0];
                            boolean metadataMatch = isZstdDocument(resolver, uri);
                            PushbackInputStream probe =
                                    new PushbackInputStream((InputStream) result, 4);
                            boolean magicMatch;
                            try {
                                magicMatch = hasZstdMagic(probe);
                            } catch (Throwable t) {
                                param.setResult(probe);
                                XposedBridge.log(
                                        "QuickTest Log Zstd: read probe failed, stream restored: " + t);
                                return;
                            }

                            if (!metadataMatch && !magicMatch) {
                                param.setResult(probe);
                                return;
                            }

                            try {
                                param.setResult(
                                        CompressionEngine.openZstdInputStream(
                                                currentApplicationContext(),
                                                probe));
                                XposedBridge.log(
                                        "QuickTest Log Zstd: decoding " + uri
                                                + " metadata=" + metadataMatch
                                                + " magic=" + magicMatch);
                            } catch (Throwable t) {
                                param.setResult(probe);
                                XposedBridge.log(
                                        "QuickTest Log Zstd: decoder setup failed, stream restored: " + t);
                            }
                        }
                    });
            XposedBridge.log("QuickTest Log Zstd: read hook installed");
        } catch (Throwable t) {
            XposedBridge.log("QuickTest Log Zstd: read hook installation failed: " + t);
        }
    }

    private static void installExperimentSwitchHook(ClassLoader classLoader) {
        try {
            Class<?> fragmentBase = XposedHelpers.findClass(
                    "androidx.preference.c", classLoader);
            Method inflateMethod = null;
            for (Method method : fragmentBase.getDeclaredMethods()) {
                Class<?>[] parameters = method.getParameterTypes();
                if (method.getReturnType() == void.class
                        && parameters.length == 2
                        && parameters[0] == int.class
                        && parameters[1] == String.class) {
                    if (inflateMethod != null) {
                        throw new IOException(
                                "multiple PreferenceFragment inflate methods");
                    }
                    inflateMethod = method;
                }
            }
            if (inflateMethod == null) {
                throw new IOException(
                        "PreferenceFragment inflate method not found");
            }
            XposedBridge.hookMethod(
                    inflateMethod,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.args.length > 0
                                    && param.args[0] instanceof Integer
                                    && isExperimentPreferenceResource(
                                            param.thisObject,
                                            ((Integer) param.args[0]).intValue())) {
                                addExperimentSwitch(param.thisObject);
                            }
                        }
                    });
            XposedBridge.log(
                    "QuickTest Log Zstd: dynamic Experiment screen hook installed at "
                            + fragmentBase.getName() + "."
                            + inflateMethod.getName());
        } catch (Throwable t) {
            XposedBridge.log("QuickTest Log Zstd: Experiment hook installation failed: " + t);
        }
    }

    private static boolean isExperimentPreferenceResource(
            Object fragment, int resourceId) {
        try {
            Context context = (Context) XposedHelpers.callMethod(fragment, "p");
            return context != null
                    && "pref_experiment".equals(
                            context.getResources().getResourceEntryName(resourceId));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Replaces the native POCO gzip branch whenever zstd or custom gzip
     * settings are active. Compression runs inside the original archive call,
     * so QuickTest's existing waiting overlay remains visible until commit.
     */
    private static void installArchiveHooks(ClassLoader classLoader) {
        try {
            final Class<?> serviceClass =
                    XposedHelpers.findClass("com.qtrun.sys.TestService", classLoader);
            final Class<?> handlerBase =
                    XposedHelpers.findClass("com.qtrun.sys.f", classLoader);

            XposedHelpers.findAndHookMethod(
                    serviceClass,
                    "setLogFileHandler",
                    Object.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args.length > 0 && param.args[0] != null) {
                                logFileHandler = param.args[0];
                                installHandlerRenameHook(
                                        param.args[0].getClass());
                                XposedBridge.log("QuickTest Log Zstd: log handler captured");
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(
                    serviceClass,
                    "archive",
                    String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Object handler = logFileHandler;
                            Context context = getHandlerContext(handler);
                            if (handler == null
                                    || context == null
                                    || param.args.length == 0
                                    || !(param.args[0] instanceof String)) {
                                return;
                            }

                            CompressionEngine.Settings settings =
                                    CompressionEngine.Settings.read(context);
                            if (!settings.replacesNativeGzip()) {
                                return;
                            }
                            ArchiveSession session =
                                    new ArchiveSession(
                                            (String) param.args[0],
                                            handler,
                                            settings);
                            ACTIVE_ARCHIVE.set(session);
                            crossThreadArchive = session;
                            param.setObjectExtra(ARCHIVE_EXTRA, session);
                            XposedBridge.log(
                                    "QuickTest Log Zstd: custom archive begin; format="
                                            + settings.format.label
                                            + "; level=" + settings.level()
                                            + "; threads=" + settings.threads()
                                            + "; destination="
                                            + session.destinationBase);
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param)
                                throws Throwable {
                            Object extra = param.getObjectExtra(ARCHIVE_EXTRA);
                            if (!(extra instanceof ArchiveSession)) {
                                return;
                            }

                            ArchiveSession session = (ArchiveSession) extra;
                            ACTIVE_ARCHIVE.remove();
                            INTERNAL_HANDLER_IO.remove();
                            if (session.asynchronous) {
                                XposedBridge.log(
                                        "QuickTest Log Zstd: manual archive "
                                                + "continues asynchronously");
                                return;
                            }
                            if (Looper.myLooper() == Looper.getMainLooper()) {
                                startArchiveFinishAsync(session);
                                return;
                            }
                            finishArchiveSynchronously(session);
                            clearCrossThreadArchive(session);
                            if (session.failure != null) {
                                param.setThrowable(new IOException(
                                        "custom log compression failed",
                                        session.failure));
                            } else if (!session.directSaved) {
                                param.setThrowable(new IOException(
                                        "custom log compression ended without an archive"));
                            } else {
                                XposedBridge.log(
                                        "QuickTest Log Zstd: archive committed synchronously -> "
                                                + session.finalPath);
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(
                    handlerBase,
                    "exists",
                    String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            ArchiveSession session = getActiveArchiveSession();
                            if (session == null
                                    || Boolean.TRUE.equals(INTERNAL_HANDLER_IO.get())
                                    || param.args.length == 0
                                    || !(param.args[0] instanceof String)) {
                                return;
                            }

                            String path = (String) param.args[0];
                            if (!Boolean.TRUE.equals(param.getResult())
                                    || !isRawArchiveSource(path, session.destinationBase)
                                    || getHandlerSize(param.thisObject, path) <= 0L) {
                                return;
                            }

                            synchronized (session) {
                                if (session.sourcePath != null
                                        && !session.sourcePath.equals(path)) {
                                    return;
                                }
                                session.handler = param.thisObject;
                                if (session.sourcePath == null) {
                                    session.sourcePath = path;
                                }
                                session.sourceForcedMissing = true;
                            }
                            param.setResult(Boolean.FALSE);
                            XposedBridge.log(
                                    "QuickTest Log Zstd: bypass native gzip for raw source "
                                            + path + "; thread="
                                            + Thread.currentThread().getName());
                        }
                    });

            installHandlerRenameHook(handlerBase);
            XposedBridge.log("QuickTest Log Zstd: archive hooks installed");
        } catch (Throwable t) {
            XposedBridge.log(
                    "QuickTest Log Zstd: archive hook installation failed: " + t);
        }
    }

    private static void installHandlerRenameHook(Class<?> handlerClass) {
        if (handlerClass == null) {
            return;
        }
        synchronized (RENAME_HOOK_LOCK) {
            if (hookedRenameHandlerClasses.contains(handlerClass)) {
                return;
            }
            Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(
                    handlerClass,
                    "renameTo",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param)
                                throws Throwable {
                            handleArchiveRename(param);
                        }
                    });
            hookedRenameHandlerClasses.add(handlerClass);
            XposedBridge.log(
                    "QuickTest Log Zstd: rename hook resolved dynamically for "
                            + handlerClass.getName()
                            + "; methods=" + hooks.size());
        }
    }

    private static void handleArchiveRename(
            XC_MethodHook.MethodHookParam param) throws Throwable {
        ArchiveSession session = getActiveArchiveSession();
        if (session == null
                || Boolean.TRUE.equals(INTERNAL_HANDLER_IO.get())
                || param.args.length < 2
                || !(param.args[0] instanceof String)
                || !(param.args[1] instanceof String)) {
            return;
        }

        String from = (String) param.args[0];
        String to = (String) param.args[1];
        XposedBridge.log(
                "QuickTest Log Zstd: archive rename candidate "
                        + from + " -> " + to + "; thread="
                        + Thread.currentThread().getName());

        String rawSource;
        boolean shouldSchedule = false;
        synchronized (session) {
            session.handler = param.thisObject;
            rawSource = resolveRawSourceForRename(session, from);
            if (rawSource != null
                    && !session.conversionScheduled
                    && !session.directSaved) {
                session.conversionScheduled = true;
                shouldSchedule = true;
            }
        }
        if (rawSource == null) {
            return;
        }

        // The native rename is always suppressed for this session,
        // including a late POCO worker arriving after commit.
        param.setResult(null);
        if (shouldSchedule) {
            String stableSource = stageArchiveSource(session, rawSource, to);
            if (stableSource == null) {
                XposedBridge.log(
                        "QuickTest Log Zstd: source staging failed; "
                                + "using synchronous fallback");
                runArchiveConversion(session, rawSource, to);
                return;
            }
            // Return the native worker immediately as well. The caller can
            // otherwise wait for this rename thread, which blocks the main
            // looper and delays every progress frame until compression ends.
            startArchiveConversionAsync(session, stableSource, to);
        }
    }

    /**
     * QuickTest has a second, independent POCO FileChannel for
     * debug/trace.log. Disable that channel's native gzip whenever custom
     * compression is selected, then archive completed trace.log.0 rotations
     * with the same codec settings.
     */
    private static void installTraceLoggerHooks(ClassLoader classLoader) {
        try {
            Class<?> applicationClass =
                    XposedHelpers.findClass("com.qtrun.sys.Application", classLoader);
            XposedBridge.hookAllConstructors(
                    applicationClass,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args.length > 0
                                    && param.args[0] instanceof Context) {
                                targetContext = (Context) param.args[0];
                                startNativeArchiveGuard();
                            }
                        }
                    });
            XposedHelpers.findAndHookMethod(
                    applicationClass,
                    "setString",
                    String.class,
                    String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args.length < 2
                                    || !(param.args[0] instanceof String)
                                    || !(param.args[1] instanceof String)) {
                                return;
                            }
                            String key = (String) param.args[0];
                            String value = (String) param.args[1];
                            if ("application.dataDir".equals(key)) {
                                traceDataDirectory = value;
                                return;
                            }
                            if (!"logging".equals(key)
                                    && !"config".equals(key)) {
                                return;
                            }
                            Context context = currentApplicationContext();
                            if (context == null) {
                                return;
                            }
                            CompressionEngine.Settings settings =
                                    CompressionEngine.Settings.read(context);
                            if (!settings.replacesNativeGzip()) {
                                traceNativeGzipDisabled = false;
                                return;
                            }
                            String modified = disableNativeLogCompression(
                                    key, value);
                            boolean patched = !modified.equals(value);
                            if ("logging".equals(key)) {
                                traceNativeGzipDisabled = patched;
                            }
                            param.args[1] = modified;
                            XposedBridge.log(
                                    "QuickTest Log Zstd: native log gzip config patched="
                                            + patched + "; key=" + key + "; "
                                            + "format=" + settings.format.label
                                            + "; level=" + settings.level()
                                            + "; threads=" + settings.threads());
                        }
                    });

            XposedBridge.hookAllMethods(
                    applicationClass,
                    "start",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            startTraceLogObserver();
                        }
                    });
            XposedBridge.log("QuickTest Log Zstd: trace rotation hooks installed");
        } catch (Throwable failure) {
            XposedBridge.log(
                    "QuickTest Log Zstd: trace rotation hook installation failed: "
                            + failure);
        }
    }

    private static Context currentApplicationContext() {
        try {
            Context context = targetContext;
            return context == null ? null : context.getApplicationContext();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * FileChannelAuto starts ArchiveCompressor directly from native code, so
     * Java archive hooks never see automatic rotations. Replace only its
     * virtual run slot while custom compression is active. The replacement is
     * an existing ARM64 return instruction in the same image. Native code
     * resolves the RTTI/typeinfo/vtable graph at runtime, so no app-version
     * offset is embedded in the module. This avoids modifying executable code
     * and leaves normal gzip untouched when all settings are at defaults.
     */
    private static void startNativeArchiveGuard() {
        final long generation = ++nativeArchiveGuardGeneration;
        Thread guard = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int attempt = 0;
                        attempt < 200
                                && generation == nativeArchiveGuardGeneration
                                && !nativeArchiveGuardInstalled;
                        attempt++) {
                    try {
                        Context context = currentApplicationContext();
                        if (context != null) {
                            CompressionEngine.Settings settings =
                                    CompressionEngine.Settings.read(context);
                            if (!settings.replacesNativeGzip()) {
                                XposedBridge.log(
                                        "QuickTest Log Zstd: native automatic "
                                                + "gzip retained for default settings");
                                return;
                            }
                            if (installNativeArchiveGuard(settings)) {
                                return;
                            }
                        }
                        Thread.sleep(25L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Throwable failure) {
                        if (attempt == 199) {
                            XposedBridge.log(
                                    "QuickTest Log Zstd: native automatic gzip "
                                            + "guard failed: " + failure);
                        }
                    }
                }
                if (!nativeArchiveGuardInstalled) {
                    XposedBridge.log(
                            "QuickTest Log Zstd: native automatic gzip guard "
                                    + "timed out");
                }
            }
        }, "QuickTest-Native-Archive-Guard");
        guard.setDaemon(true);
        guard.start();
    }

    private static boolean installNativeArchiveGuard(
            CompressionEngine.Settings settings) throws Throwable {
        synchronized (NATIVE_ARCHIVE_GUARD_LOCK) {
            if (nativeArchiveGuardInstalled) {
                return true;
            }
            ensureNativeGuardLoaded();
            long slotOffset = installArchiveCompressorGuardNative();
            if (slotOffset <= 0L) {
                throw new IOException(
                        "dynamic ArchiveCompressor guard failed: "
                                + nativeGuardError(slotOffset));
            }
            nativeArchiveGuardInstalled = true;
            XposedBridge.log(
                    "QuickTest Log Zstd: native automatic gzip dynamically "
                            + "disabled at ArchiveCompressor::run; "
                            + "vtableSlotOffset=0x"
                            + Long.toHexString(slotOffset)
                            + "; format="
                            + settings.format.label
                            + "; level=" + settings.level()
                            + "; threads=" + settings.threads());
            return true;
        }
    }

    private static synchronized void ensureNativeGuardLoaded()
            throws Throwable {
        if (nativeGuardLibraryLoaded) {
            return;
        }
        Context context = currentApplicationContext();
        if (context == null) {
            throw new IOException("target context unavailable");
        }
        String apk = moduleApkPath;
        if (apk != null && Build.SUPPORTED_ABIS.length > 0) {
            String abi = Build.SUPPORTED_ABIS[0];
            String extractedAbi = "arm64-v8a".equals(abi)
                    ? "arm64"
                    : ("armeabi-v7a".equals(abi) ? "arm" : abi);
            File installDirectory = new File(apk).getParentFile();
            File library = new File(
                    installDirectory,
                    "lib/" + extractedAbi + "/libqtguard.so");
            System.load(library.getAbsolutePath());
        } else {
            Context moduleContext = context.createPackageContext(
                    MODULE_PACKAGE,
                    Context.CONTEXT_INCLUDE_CODE
                            | Context.CONTEXT_IGNORE_SECURITY);
            File library = new File(
                    moduleContext.getApplicationInfo().nativeLibraryDir,
                    "libqtguard.so");
            System.load(library.getAbsolutePath());
        }
        nativeGuardLibraryLoaded = true;
    }

    private static native long installArchiveCompressorGuardNative();

    private static String nativeGuardError(long code) {
        switch ((int) code) {
            case -1:
                return "target library not loaded";
            case -2:
                return "unsupported or invalid target ELF image";
            case -3:
                return "ArchiveCompressor RTTI was not unique";
            case -4:
                return "ArchiveCompressor typeinfo was not unique";
            case -5:
                return "ArchiveCompressor vtable was not unique";
            case -6:
                return "ArchiveCompressor vtable validation failed";
            case -7:
                return "ArchiveCompressor return stub was not found";
            case -8:
                return "vtable page permissions were unavailable";
            case -9:
                return "vtable page could not be made writable";
            case -10:
                return "ArchiveCompressor run slot changed during patch";
            case -11:
                return "vtable page permissions could not be restored";
            case -12:
                return "ArchiveCompressor run slot verification failed";
            default:
                return "native error " + code;
        }
    }

    /**
     * QuickTest feeds both a POCO properties document and its downloaded XML
     * configuration into ArchNative. Patch only channel/logging compression
     * controls; protocol payload compression remains untouched.
     */
    static String disableNativeLogCompression(
            String key, String value) {
        String modified = CHANNEL_COMPRESS_PROPERTY.matcher(value)
                .replaceAll("$1false");
        if (!"config".equals(key)
                || !containsIgnoreCase(modified, "FileChannel")) {
            return modified;
        }
        modified = XML_COMPRESS_PROPERTY.matcher(modified)
                .replaceAll("$1false$2");
        modified = XML_COMPRESS_ATTRIBUTE.matcher(modified)
                .replaceAll("$1false$2");
        return modified;
    }

    private static boolean containsIgnoreCase(String text, String fragment) {
        return text != null
                && fragment != null
                && text.toLowerCase(Locale.ROOT)
                        .contains(fragment.toLowerCase(Locale.ROOT));
    }

    private static void startTraceLogObserver() {
        String dataDirectory = traceDataDirectory;
        if (dataDirectory == null) {
            return;
        }
        File debugDirectory = new File(dataDirectory, "debug");
        if (!debugDirectory.exists() && !debugDirectory.mkdirs()) {
            XposedBridge.log(
                    "QuickTest Log Zstd: trace directory unavailable: "
                            + debugDirectory);
            return;
        }
        TraceLogObserver previous = traceLogObserver;
        if (previous != null) {
            previous.stopWatching();
        }
        TraceLogObserver observer = new TraceLogObserver(debugDirectory);
        traceLogObserver = observer;
        observer.startWatching();
        registerCompressionPreferenceListener(debugDirectory);
        scheduleTraceRotation(debugDirectory);
        ArrayList<File> automaticRoots = new ArrayList<File>();
        automaticRoots.add(new File(dataDirectory));
        File nsgDirectory = new File("/storage/emulated/0/NSG");
        if (!sameCanonicalFile(nsgDirectory, new File(dataDirectory))) {
            automaticRoots.add(nsgDirectory);
        }
        startAutomaticLogMonitor(automaticRoots);
        XposedBridge.log(
                "QuickTest Log Zstd: watching trace rotations in " + debugDirectory);
    }

    private static void registerCompressionPreferenceListener(
            final File debugDirectory) {
        if (compressionPreferenceListener != null) {
            return;
        }
        final Context context = currentApplicationContext();
        if (context == null) {
            return;
        }
        final SharedPreferences preferences = context.getSharedPreferences(
                context.getPackageName() + CompressionEngine.PREFS_SUFFIX,
                Context.MODE_PRIVATE);
        SharedPreferences.OnSharedPreferenceChangeListener listener =
                new SharedPreferences.OnSharedPreferenceChangeListener() {
                    @Override
                    public void onSharedPreferenceChanged(
                            SharedPreferences sharedPreferences, String key) {
                        if (!isCompressionPreference(key)) {
                            return;
                        }
                        XposedBridge.log(
                                "QuickTest Log Zstd: compression preference changed: "
                                        + key);
                        scheduleTraceRotation(debugDirectory);
                        CompressionEngine.Settings settings =
                                CompressionEngine.Settings.read(context);
                        if (settings.replacesNativeGzip()
                                != traceNativeGzipDisabled) {
                            scheduleQuickTestRestart(context);
                        }
                    }
                };
        compressionPreferenceListener = listener;
        preferences.registerOnSharedPreferenceChangeListener(listener);
    }

    private static boolean isCompressionPreference(String key) {
        return CompressionEngine.PREF_ZSTD.equals(key)
                || CompressionEngine.PREF_GZIP_LEVEL.equals(key)
                || CompressionEngine.PREF_GZIP_THREADS.equals(key)
                || CompressionEngine.PREF_ZSTD_LEVEL.equals(key)
                || CompressionEngine.PREF_ZSTD_THREADS.equals(key);
    }

    private static void scheduleQuickTestRestart(final Context context) {
        if (restartScheduled) {
            return;
        }
        restartScheduled = true;
        try {
            Intent launch = context.getPackageManager()
                    .getLaunchIntentForPackage(context.getPackageName());
            if (launch == null) {
                restartScheduled = false;
                return;
            }
            launch.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            PendingIntent pending = PendingIntent.getActivity(
                    context,
                    4823,
                    launch,
                    PendingIntent.FLAG_CANCEL_CURRENT
                            | PENDING_INTENT_FLAG_IMMUTABLE);
            AlarmManager alarm =
                    (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (alarm == null) {
                restartScheduled = false;
                return;
            }
            alarm.set(
                    AlarmManager.ELAPSED_REALTIME,
                    SystemClock.elapsedRealtime() + 1200L,
                    pending);
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(
                            context,
                            "Compression settings saved. Restarting QuickTest.",
                            Toast.LENGTH_SHORT).show();
                }
            });
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    android.os.Process.killProcess(android.os.Process.myPid());
                }
            }, 350L);
        } catch (Throwable failure) {
            restartScheduled = false;
            XposedBridge.log(
                    "QuickTest Log Zstd: automatic restart scheduling failed: "
                            + failure);
        }
    }

    private static final class TraceLogObserver extends FileObserver {
        final File directory;

        TraceLogObserver(File directory) {
            super(
                    directory.getAbsolutePath(),
                    FileObserver.CREATE
                            | FileObserver.CLOSE_WRITE
                            | FileObserver.MOVED_TO);
            this.directory = directory;
        }

        @Override
        public void onEvent(int event, String path) {
            if (path == null) {
                return;
            }
            String lower = path.toLowerCase(Locale.ROOT);
            if ("trace.log.0".equals(lower)
                    || "trace.log.0.gz".equals(lower)) {
                scheduleTraceRotation(directory);
            }
        }
    }

    /**
     * ArchNative's FileChannelAuto does not use TestService.archive(). Monitor
     * its complete log tree and take over stable rotated files. This covers
     * native names such as *.log.N.gz, *.log.gz.N and uncompressed *.log.N.
     */
    private static void startAutomaticLogMonitor(final ArrayList<File> roots) {
        final long generation = ++automaticLogMonitorGeneration;
        // A native rotate is a rename, so its lastModified value remains the
        // time of the first write rather than the time the archive name
        // appeared. Keep this aligned with the 15-minute filename probe.
        automaticLogMonitorStartedMillis =
                System.currentTimeMillis() - 16L * 60_000L;
        Thread monitor = new Thread(new Runnable() {
            @Override
            public void run() {
                while (generation == automaticLogMonitorGeneration) {
                    try {
                        for (File root : roots) {
                            scanAutomaticLogs(root, 0);
                        }
                        scanPredictedNsgLogs();
                        Thread.sleep(1500L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Throwable failure) {
                        XposedBridge.log(
                                "QuickTest Log Zstd: automatic log scan failed: "
                                        + failure);
                        try {
                            Thread.sleep(3000L);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
            }
        }, "QuickTest-Automatic-Archive");
        monitor.setDaemon(true);
        monitor.start();
        XposedBridge.log(
                "QuickTest Log Zstd: automatic log tree monitor started: "
                        + roots);
        for (File root : roots) {
            File[] children = root.listFiles();
            XposedBridge.log(
                    "QuickTest Log Zstd: automatic root probe "
                            + root
                            + "; exists=" + root.exists()
                            + "; directory=" + root.isDirectory()
                            + "; readable=" + root.canRead()
                            + "; entries="
                            + (children == null ? -1 : children.length));
        }
    }

    private static boolean sameCanonicalFile(File first, File second) {
        try {
            return first.getCanonicalFile().equals(second.getCanonicalFile());
        } catch (IOException ignored) {
            return first.getAbsolutePath().equals(second.getAbsolutePath());
        }
    }

    /**
     * Android's emulated-storage FUSE layer can allow direct access to an
     * existing NSG file while filtering it from directory listings after the
     * app UID changes. FileChannelAuto names rotations with MMddHHmm, so probe
     * recent direct paths derived from every active NSG *.log descriptor.
     */
    private static void scanPredictedNsgLogs() {
        Set<String> activePaths = new HashSet<String>();
        activePaths.add("/storage/emulated/0/NSG/test.log");
        File descriptors = new File("/proc/self/fd");
        File[] entries = descriptors.listFiles();
        if (entries != null) {
            for (File descriptor : entries) {
                try {
                    String path = descriptor.getCanonicalPath()
                            .replace('\\', '/');
                    if (path.contains("/NSG/")
                            && path.toLowerCase(Locale.ROOT).endsWith(".log")) {
                        activePaths.add(path);
                    }
                } catch (Throwable ignored) {
                    // Descriptor may close while being inspected.
                }
            }
        }

        SimpleDateFormat timestamp =
                new SimpleDateFormat("MMddHHmm", Locale.ROOT);
        long now = System.currentTimeMillis();
        for (String activePath : activePaths) {
            if (!activePath.toLowerCase(Locale.ROOT).endsWith(".log")) {
                continue;
            }
            String prefix =
                    activePath.substring(0, activePath.length() - 4);
            for (int minutesAgo = 0; minutesAgo <= 15; minutesAgo++) {
                String stamp = timestamp.format(
                        new Date(now - minutesAgo * 60_000L));
                scanAutomaticLogs(
                        new File(prefix + "." + stamp + ".log"), 0);
                for (int duplicate = 0; duplicate <= 3; duplicate++) {
                    scanAutomaticLogs(
                            new File(
                                    prefix + "." + stamp + "."
                                            + duplicate + ".log"),
                            0);
                }
            }
        }
    }

    private static void scanAutomaticLogs(File entry, int depth) {
        if (entry == null || depth > 8 || !entry.exists()) {
            return;
        }
        if (entry.isDirectory()) {
            File[] children = entry.listFiles();
            if (children == null) {
                return;
            }
            for (File child : children) {
                scanAutomaticLogs(child, depth + 1);
            }
            return;
        }
        if (!isAutomaticArchiveCandidate(entry)) {
            return;
        }
        if (entry.lastModified() < automaticLogMonitorStartedMillis) {
            return;
        }

        Context context = currentApplicationContext();
        if (context == null) {
            return;
        }
        CompressionEngine.Settings settings =
                CompressionEngine.Settings.read(context);
        if (!settings.replacesNativeGzip()) {
            return;
        }

        String path = entry.getAbsolutePath();
        String signature = entry.length() + ":" + entry.lastModified();
        synchronized (AUTOMATIC_LOG_LOCK) {
            if (signature.equals(automaticLogCompleted.get(path))) {
                return;
            }
            String previous = automaticLogPending.put(path, signature);
            if (!signature.equals(previous)) {
                return;
            }
            automaticLogPending.remove(path);
        }

        try {
            convertAutomaticArchive(context, entry, settings);
        } catch (Throwable failure) {
            XposedBridge.log(
                    "QuickTest Log Zstd: automatic archive conversion failed: "
                            + entry + "; " + failure);
        }
    }

    static boolean isAutomaticArchiveCandidate(File file) {
        String name = file.getName().toLowerCase(Locale.ROOT);
        if (file.length() <= 0L
                || name.endsWith(".part")
                || name.endsWith(".zst")
                || name.endsWith(".zstd")
                || name.startsWith("test_")) {
            return false;
        }
        String path = file.getAbsolutePath().replace('\\', '/')
                .toLowerCase(Locale.ROOT);
        if (path.contains("/debug/trace.log")) {
            return false;
        }
        boolean looksLikeLog = path.contains("/log")
                || name.matches(
                        ".*(?:log|dlf|pcap|ipcap|mdm|sdm|muxraw|"
                                + "ntas|dcf|wc)(?:\\.|$).*");
        boolean gzip = looksLikeLog && (name.endsWith(".gz")
                || name.matches(".*\\.gz\\.\\d+$")
                || name.matches(".*\\.\\d+\\.gz$"));
        boolean numberedRaw = name.matches(".*\\.\\d+$")
                && (looksLikeLog
                        || name.matches(
                                ".*(?:log|dlf|pcap|ipcap|mdm|sdm|muxraw|"
                                        + "ntas|dcf|wc)\\.\\d+$"));
        boolean timestampedRaw = name.matches(
                ".*\\.\\d{6,}(?:\\.\\d+)?\\."
                        + "(?:log|dlf|pcap|ipcap|mdm|sdm|muxraw|"
                        + "ntas|dcf|wc)$");
        return gzip || numberedRaw || timestampedRaw;
    }

    private static void convertAutomaticArchive(
            Context context,
            File source,
            CompressionEngine.Settings settings) throws IOException {
        String destinationPath = automaticDestination(
                source.getAbsolutePath(), settings.format);
        File destination = new File(destinationPath);
        CompressionEngine.Result result;
        try {
            result = CompressionEngine.compressFile(
                    context,
                    source,
                    destination,
                    settings,
                    new AutomaticProgressSink(source.getName(), settings));
        } catch (IOException fileFailure) {
            if (convertAutomaticArchiveWithHandler(
                    source, settings, fileFailure)) {
                synchronized (AUTOMATIC_LOG_LOCK) {
                    automaticLogCompleted.put(
                            source.getAbsolutePath(), "handler-committed");
                    automaticLogPending.remove(source.getAbsolutePath());
                }
                return;
            }
            throw fileFailure;
        }
        String finalSignature =
                destination.length() + ":" + destination.lastModified();
        synchronized (AUTOMATIC_LOG_LOCK) {
            automaticLogCompleted.put(
                    destination.getAbsolutePath(), finalSignature);
            automaticLogPending.remove(source.getAbsolutePath());
            if (!source.equals(destination)) {
                automaticLogCompleted.remove(source.getAbsolutePath());
            }
        }
        XposedBridge.log(
                "QuickTest Log Zstd: automatic rotate committed; format="
                        + settings.format.label
                        + "; level=" + settings.level()
                        + "; threads=" + settings.threads()
                        + "; inputBytes=" + result.inputBytes
                        + "; outputBytes=" + result.outputBytes
                        + "; source=" + source
                        + "; output=" + destination);
    }

    private static boolean convertAutomaticArchiveWithHandler(
            File source,
            CompressionEngine.Settings settings,
            IOException fileFailure) {
        Object handler = logFileHandler;
        String normalized = source.getAbsolutePath().replace('\\', '/');
        if (handler == null || !normalized.contains("/NSG/")) {
            return false;
        }
        String virtualSource = "/" + source.getName();
        String gzipDestination = uniqueAutomaticDestination(
                handler, virtualSource, settings.format);
        ArchiveSession session =
                new ArchiveSession(
                        virtualSource,
                        handler,
                        settings,
                        new AutomaticProgressSink(
                                source.getName(), settings));
        try {
            saveRawLogAsCompressed(
                    session, virtualSource, gzipDestination);
            XposedBridge.log(
                    "QuickTest Log Zstd: automatic rotate committed through "
                            + "NSG document handler; format="
                            + settings.format.label
                            + "; level=" + settings.level()
                            + "; threads=" + settings.threads()
                            + "; source=" + virtualSource
                            + "; output=" + session.finalPath
                            + "; directFileError=" + fileFailure);
            return true;
        } catch (Throwable handlerFailure) {
            XposedBridge.log(
                    "QuickTest Log Zstd: NSG handler fallback failed for "
                            + virtualSource + ": " + handlerFailure);
            return false;
        }
    }

    private static String uniqueAutomaticDestination(
            Object handler,
            String virtualSource,
            CompressionEngine.Format format) {
        String gzipCandidate = virtualSource + ".gz";
        String finalCandidate = makeCompressedDestination(
                gzipCandidate, format);
        if (!existsWithoutCreating(handler, finalCandidate)) {
            return gzipCandidate;
        }
        String lower = virtualSource.toLowerCase(Locale.ROOT);
        int extension = lower.lastIndexOf(".log");
        String prefix = extension >= 0
                ? virtualSource.substring(0, extension)
                : virtualSource;
        String suffix = extension >= 0
                ? virtualSource.substring(extension)
                : "";
        for (int duplicate = 0; duplicate < 1000; duplicate++) {
            gzipCandidate =
                    prefix + "." + duplicate + suffix + ".gz";
            finalCandidate = makeCompressedDestination(
                    gzipCandidate, format);
            if (!existsWithoutCreating(handler, finalCandidate)) {
                return gzipCandidate;
            }
        }
        return prefix + "." + System.currentTimeMillis() + suffix + ".gz";
    }

    static String automaticDestination(
            String sourcePath, CompressionEngine.Format format) {
        String lower = sourcePath.toLowerCase(Locale.ROOT);
        String extension = format.extension;
        int gzip = lower.lastIndexOf(".gz");
        if (gzip >= 0
                && (gzip + 3 == lower.length()
                        || lower.charAt(gzip + 3) == '.')) {
            return sourcePath.substring(0, gzip)
                    + extension
                    + sourcePath.substring(gzip + 3);
        }
        if (lower.endsWith(".zst")) {
            return sourcePath.substring(0, sourcePath.length() - 4)
                    + extension;
        }
        if (lower.endsWith(".zstd")) {
            return sourcePath.substring(0, sourcePath.length() - 5)
                    + extension;
        }
        return sourcePath + extension;
    }

    private static final class AutomaticProgressSink
            implements CompressionEngine.ProgressSink {
        final String name;
        final CompressionEngine.Settings settings;
        private long lastUiNanos = -1L;
        private long lastLogNanos = -1L;
        private boolean completedShown;

        AutomaticProgressSink(
                String name, CompressionEngine.Settings settings) {
            this.name = name;
            this.settings = settings;
        }

        @Override
        public void onProgress(
                String format,
                long completedBytes,
                long totalBytes,
                long elapsedNanos) {
            boolean completed =
                    totalBytes > 0L && completedBytes >= totalBytes;
            if (completed && completedShown) {
                return;
            }
            if (lastUiNanos < 0L
                    || elapsedNanos - lastUiNanos >= 250_000_000L
                    || completed) {
                lastUiNanos = elapsedNanos;
                postCompressionStatus(
                        "Automatic rotate \u00b7 " + name,
                        settings,
                        format,
                        completedBytes,
                        totalBytes,
                        elapsedNanos);
            }
            if (lastLogNanos < 0L
                    || elapsedNanos - lastLogNanos >= 1_000_000_000L
                    || completed) {
                lastLogNanos = elapsedNanos;
                XposedBridge.log(
                        "QuickTest Log Zstd: automatic " + name + " "
                                + format + " progress "
                                + progressText(
                                        completedBytes,
                                        totalBytes,
                                        elapsedNanos));
            }
            completedShown = completed;
        }
    }

    private static void scheduleTraceRotation(final File directory) {
        final long generation = ++traceRotateGeneration;
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(500L);
                    if (generation != traceRotateGeneration) {
                        return;
                    }
                    compressTraceRotation(directory);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (Throwable failure) {
                    XposedBridge.log(
                            "QuickTest Log Zstd: trace rotation failed: " + failure);
                }
            }
        }, "QuickTest-Trace-Archive");
        worker.setDaemon(true);
        worker.start();
    }

    private static void compressTraceRotation(File directory) throws IOException {
        synchronized (TRACE_ROTATE_LOCK) {
            Context context = currentApplicationContext();
            if (context == null) {
                return;
            }
            CompressionEngine.Settings settings =
                    CompressionEngine.Settings.read(context);
            if (!traceNativeGzipDisabled && !settings.replacesNativeGzip()) {
                // Original gzip mode: observe only, leave POCO output intact.
                return;
            }
            File raw = new File(directory, "trace.log.0");
            File nativeGzip = new File(directory, "trace.log.0.gz");
            File source = raw.exists() && raw.length() > 0L ? raw : nativeGzip;
            if (!source.exists() || source.length() == 0L) {
                return;
            }

            String extension = settings.format.extension;
            File oldest = new File(directory, "trace.log.2" + extension);
            if (oldest.exists() && !oldest.delete()) {
                throw new IOException("purge trace archive failed: " + oldest);
            }
            for (int index = 1; index >= 0; index--) {
                File from = new File(
                        directory, "trace.log." + index + extension);
                File to = new File(
                        directory, "trace.log." + (index + 1) + extension);
                if (from.exists() && !from.renameTo(to)) {
                    throw new IOException(
                            "rotate trace archive failed: " + from + " -> " + to);
                }
            }

            File destination = new File(directory, "trace.log.0" + extension);
            CompressionEngine.Result result = CompressionEngine.compressFile(
                    context,
                    source,
                    destination,
                    settings,
                    new TraceProgressSink(settings));
            if (!traceNativeGzipDisabled && source.equals(nativeGzip)) {
                XposedBridge.log(
                        "QuickTest Log Zstd: live setting fallback converted a "
                                + "completed native gzip; restart QuickTest to "
                                + "disable native gzip before the next rotate");
            }
            if (settings.format == CompressionEngine.Format.ZSTD
                    && nativeGzip.exists()
                    && !nativeGzip.equals(destination)) {
                //noinspection ResultOfMethodCallIgnored
                nativeGzip.delete();
            }
            XposedBridge.log(
                    "QuickTest Log Zstd: trace rotate committed; format="
                            + settings.format.label
                            + "; level=" + settings.level()
                            + "; threads=" + settings.threads()
                            + "; inputBytes=" + result.inputBytes
                            + "; outputBytes=" + result.outputBytes
                            + "; output=" + destination);
        }
    }

    private static final class TraceProgressSink
            implements CompressionEngine.ProgressSink {
        final CompressionEngine.Settings settings;
        private long lastUiNanos = -1L;
        private long lastLogNanos = -1L;
        private boolean completedShown;

        TraceProgressSink(CompressionEngine.Settings settings) {
            this.settings = settings;
        }

        @Override
        public void onProgress(
                String format,
                long completedBytes,
                long totalBytes,
                long elapsedNanos) {
            boolean completed =
                    totalBytes > 0L && completedBytes >= totalBytes;
            if (completed && completedShown) {
                return;
            }
            if (lastUiNanos < 0L
                    || elapsedNanos - lastUiNanos >= 250_000_000L
                    || completed) {
                lastUiNanos = elapsedNanos;
                postCompressionStatus(
                        "trace rotate",
                        settings,
                        format,
                        completedBytes,
                        totalBytes,
                        elapsedNanos);
            }
            if (lastLogNanos < 0L
                    || elapsedNanos - lastLogNanos >= 1_000_000_000L
                    || completed) {
                lastLogNanos = elapsedNanos;
                XposedBridge.log(
                        "QuickTest Log Zstd: trace " + format + " progress "
                                + progressText(
                                        completedBytes,
                                        totalBytes,
                                        elapsedNanos));
            }
            completedShown = completed;
        }
    }

    private static void installSaveToastHook() {
        try {
            XposedHelpers.findAndHookMethod(
                    Context.class,
                    "getString",
                    int.class,
                    Object[].class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!(param.thisObject instanceof Context)
                                    || param.args.length < 2
                                    || !(param.args[1] instanceof Object[])) {
                                return;
                            }
                            CompressionEngine.Settings settings =
                                    CompressionEngine.Settings.read(
                                            (Context) param.thisObject);
                            if (!settings.replacesNativeGzip()) {
                                return;
                            }
                            Object[] values = (Object[]) param.args[1];
                            for (int i = 0; i < values.length; i++) {
                                if (values[i] instanceof String) {
                                    String value = (String) values[i];
                                    String lower =
                                            value.toLowerCase(Locale.ROOT);
                                    if (settings.format
                                                    == CompressionEngine.Format.ZSTD
                                            && lower.endsWith(".log.gz")) {
                                        value = value.substring(
                                                0, value.length() - 3)
                                                + ".zst";
                                        values[i] = value;
                                        lower = value.toLowerCase(Locale.ROOT);
                                    }
                                    if (lower.endsWith(".log.gz")
                                            || lower.endsWith(".log.zst")
                                            || lower.endsWith(".log.zstd")) {
                                        param.setObjectExtra(
                                                SAVE_TOAST_PATH_EXTRA, value);
                                    }
                                }
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object path = param.getObjectExtra(
                                    SAVE_TOAST_PATH_EXTRA);
                            ArchiveSession session = crossThreadArchive;
                            if (path instanceof String
                                    && session != null
                                    && session.asynchronous
                                    && !session.directSaved) {
                                param.setResult(
                                        "Saving log in background...\n" + path);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("QuickTest Log Zstd: save toast hook installation failed: " + t);
        }
    }

    /** Adds all persisted compression controls to Settings -> Experiment. */
    private static void addExperimentSwitch(Object fragment) {
        try {
            Object manager = XposedHelpers.getObjectField(fragment, "Y");
            Object screen = XposedHelpers.getObjectField(manager, "g");
            Context context = (Context) XposedHelpers.callMethod(fragment, "p");
            if (manager == null || screen == null || context == null) {
                return;
            }

            @SuppressWarnings("unchecked")
            ArrayList<Object> children =
                    (ArrayList<Object>) XposedHelpers.getObjectField(screen, "Q");
            if (children == null) {
                return;
            }
            PreferenceFields preferenceFields = resolvePreferenceFields(
                    fragment, children);

            boolean changed = false;
            changed |= addSwitchPreference(
                    fragment,
                    manager,
                    screen,
                    children,
                    context,
                    preferenceFields,
                    CompressionEngine.PREF_ZSTD,
                    "Save logs as Zstandard (.zst)",
                    "When enabled, every log archive and automatic rotate "
                            + "uses Zstandard without running gzip. "
                            + "When disabled, the GZIP settings below are used. "
                            + "QuickTest restarts automatically when the native "
                            + "logger mode changes.",
                    CompressionEngine.Settings.read(context).format
                            == CompressionEngine.Format.ZSTD);

            changed |= addListPreference(
                    fragment,
                    manager,
                    screen,
                    children,
                    context,
                    preferenceFields,
                    CompressionEngine.PREF_GZIP_LEVEL,
                    "GZIP compression level",
                    new String[] {
                            "1 - Fastest",
                            "2", "3", "4", "5",
                            "6 - Default",
                            "7", "8",
                            "9 - Smallest"
                    },
                    new String[] {"1", "2", "3", "4", "5", "6", "7", "8", "9"},
                    Integer.toString(CompressionEngine.Settings.read(context).gzipLevel));

            changed |= addListPreference(
                    fragment,
                    manager,
                    screen,
                    children,
                    context,
                    preferenceFields,
                    CompressionEngine.PREF_GZIP_THREADS,
                    "GZIP worker threads",
                    threadEntries(),
                    threadValues(),
                    currentPreferenceString(
                            context, CompressionEngine.PREF_GZIP_THREADS, "1"));

            changed |= addListPreference(
                    fragment,
                    manager,
                    screen,
                    children,
                    context,
                    preferenceFields,
                    CompressionEngine.PREF_ZSTD_LEVEL,
                    "Zstandard compression level",
                    new String[] {
                            "1 - Fastest",
                            "3 - Default",
                            "6", "9", "12", "15", "19", "22 - Smallest"
                    },
                    new String[] {"1", "3", "6", "9", "12", "15", "19", "22"},
                    Integer.toString(CompressionEngine.Settings.read(context).zstdLevel));

            changed |= addListPreference(
                    fragment,
                    manager,
                    screen,
                    children,
                    context,
                    preferenceFields,
                    CompressionEngine.PREF_ZSTD_THREADS,
                    "Zstandard worker threads",
                    threadEntries(),
                    threadValues(),
                    currentPreferenceString(
                            context, CompressionEngine.PREF_ZSTD_THREADS, "1"));

            if (changed) {
                XposedHelpers.callMethod(screen, "n");
                Object recycler = XposedHelpers.getObjectField(fragment, "Z");
                if (recycler != null) {
                    Object adapter = XposedHelpers.callMethod(recycler, "getAdapter");
                    if (adapter != null) {
                        XposedHelpers.callMethod(adapter, "notifyDataSetChanged");
                    }
                }
                XposedBridge.log(
                        "QuickTest Log Zstd: Experiment compression settings added");
            }
        } catch (Throwable t) {
            XposedBridge.log(
                    "QuickTest Log Zstd: adding Experiment settings failed: " + t);
        }
    }

    private static boolean addSwitchPreference(
            Object fragment,
            Object manager,
            Object screen,
            ArrayList<Object> children,
            Context context,
            PreferenceFields fields,
            String key,
            String title,
            String summary,
            boolean checked) throws Throwable {
        if (XposedHelpers.callMethod(fragment, "d", key) != null) {
            return false;
        }
        Class<?> preferenceClass = XposedHelpers.findClass(
                "androidx.preference.SwitchPreferenceCompat",
                fragment.getClass().getClassLoader());
        Object preference = newPreference(
                preferenceClass, context, fields, key, title, summary);
        XposedHelpers.setBooleanField(preference, "O", checked);
        attachPreference(preference, manager, screen, children);
        return true;
    }

    private static boolean addListPreference(
            Object fragment,
            Object manager,
            Object screen,
            ArrayList<Object> children,
            Context context,
            PreferenceFields fields,
            String key,
            String title,
            String[] entries,
            String[] values,
            String currentValue) throws Throwable {
        if (XposedHelpers.callMethod(fragment, "d", key) != null) {
            return false;
        }
        Class<?> preferenceClass = XposedHelpers.findClass(
                "androidx.preference.ListPreference",
                fragment.getClass().getClassLoader());
        Object preference = newPreference(
                preferenceClass, context, fields, key, title, null);
        XposedHelpers.setObjectField(preference, "U", entries);
        XposedHelpers.setObjectField(preference, "V", values);
        XposedHelpers.setObjectField(preference, "W", currentValue);
        XposedHelpers.setObjectField(preference, "X", "%s");
        XposedHelpers.setBooleanField(preference, "Y", true);
        attachPreference(preference, manager, screen, children);
        return true;
    }

    private static PreferenceFields resolvePreferenceFields(
            Object fragment,
            ArrayList<Object> children) throws Throwable {
        ClassLoader classLoader = fragment.getClass().getClassLoader();
        Class<?> preferenceClass = XposedHelpers.findClass(
                "androidx.preference.Preference", classLoader);
        ArrayList<Field> stringFields = new ArrayList<Field>();
        ArrayList<Field> textFields = new ArrayList<Field>();
        for (Field field : preferenceClass.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            field.setAccessible(true);
            if (field.getType() == String.class) {
                stringFields.add(field);
            } else if (field.getType() == CharSequence.class) {
                textFields.add(field);
            }
        }
        if (textFields.size() != 2) {
            throw new IOException(
                    "unexpected Preference CharSequence field count: "
                            + textFields.size());
        }

        String knownKey = "disable_service_hiagent";
        Object reference = XposedHelpers.callMethod(fragment, "d", knownKey);
        if (reference == null) {
            knownKey = null;
            for (Object child : children) {
                if (!preferenceClass.isInstance(child)) {
                    continue;
                }
                for (Field field : stringFields) {
                    Object value = field.get(child);
                    if (!(value instanceof String)
                            || ((String) value).length() == 0) {
                        continue;
                    }
                    Object found = XposedHelpers.callMethod(
                            fragment, "d", value);
                    if (found == child) {
                        reference = child;
                        knownKey = (String) value;
                        break;
                    }
                }
                if (reference != null) {
                    break;
                }
            }
        }
        if (reference == null || knownKey == null) {
            throw new IOException("Preference key reference was not found");
        }

        Field keyField = null;
        for (Field field : stringFields) {
            if (knownKey.equals(field.get(reference))) {
                if (keyField != null) {
                    throw new IOException("Preference key field was ambiguous");
                }
                keyField = field;
            }
        }
        if (keyField == null) {
            throw new IOException("Preference key field was not found");
        }

        Field firstText = textFields.get(0);
        Field secondText = textFields.get(1);
        if (firstText.getName().compareTo(secondText.getName()) > 0) {
            Field swap = firstText;
            firstText = secondText;
            secondText = swap;
        }
        String rendered = reference.toString();
        Field titleField = null;
        for (Field field : textFields) {
            Object value = field.get(reference);
            if (value == null) {
                continue;
            }
            String text = value.toString();
            if (text.length() > 0
                    && (rendered.equals(text)
                            || rendered.startsWith(text + " "))) {
                if (titleField != null) {
                    titleField = null;
                    break;
                }
                titleField = field;
            }
        }
        if (titleField == null) {
            titleField = firstText;
        }
        Field summaryField = titleField == firstText
                ? secondText : firstText;

        PreferenceFields fields = new PreferenceFields(
                keyField.getName(),
                titleField.getName(),
                summaryField.getName());
        XposedBridge.log(
                "QuickTest Log Zstd: Preference fields resolved dynamically; "
                        + "key=" + fields.key
                        + "; title=" + fields.title
                        + "; summary=" + fields.summary);
        return fields;
    }

    /**
     * Writes only fields resolved from a live target Preference. qtrun and
     * Google Play 4.8.8 use different obfuscated names for the same fields.
     */
    private static Object newPreference(
            Class<?> preferenceClass,
            Context context,
            PreferenceFields fields,
            String key,
            String title,
            String summary) throws Throwable {
        Object preference = XposedHelpers.newInstance(
                preferenceClass, context, null);
        XposedHelpers.setObjectField(preference, fields.key, key);
        XposedHelpers.setObjectField(preference, fields.title, title);
        if (summary != null) {
            XposedHelpers.setObjectField(
                    preference, fields.summary, summary);
        }
        return preference;
    }

    private static void attachPreference(
            Object preference,
            Object manager,
            Object screen,
            ArrayList<Object> children) {
        XposedHelpers.callMethod(preference, "o", manager);
        XposedHelpers.setObjectField(preference, "J", screen);
        children.add(preference);
    }

    private static String[] threadEntries() {
        return new String[] {
                "1 - Single thread",
                "2 threads",
                "4 threads",
                "8 threads",
                "Auto - Based on CPU cores"
        };
    }

    private static String[] threadValues() {
        return new String[] {"1", "2", "4", "8", "auto"};
    }

    private static String currentPreferenceString(
            Context context, String key, String defaultValue) {
        return context.getSharedPreferences(
                context.getPackageName() + CompressionEngine.PREFS_SUFFIX,
                Context.MODE_PRIVATE).getString(key, defaultValue);
    }

    private static String resolveRawSourceForRename(ArchiveSession session, String from) {
        if (session.sourcePath == null || from == null) {
            return null;
        }
        if (from.equals(session.sourcePath)
                || from.equals(session.sourcePath + ".gz")) {
            return session.sourcePath;
        }
        return null;
    }

    private static boolean isRawArchiveSource(String path, String destinationBase) {
        if (path == null) {
            return false;
        }
        String normalized = path.replace('\\', '/');
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".gz")
                || lower.endsWith(".zst")
                || lower.endsWith(".zstd")
                || lower.endsWith(".part")) {
            return false;
        }
        if (destinationBase != null
                && normalized.equals(destinationBase.replace('\\', '/'))) {
            return false;
        }
        return true;
    }

    private static boolean isGzipPath(String path) {
        return path != null && path.toLowerCase(Locale.ROOT).endsWith(".gz");
    }

    /** Writes a raw or fallback gzip source through the selected codec. */
    private static void saveRawLogAsCompressed(
            ArchiveSession session, String sourcePath, String gzipDestination) throws Throwable {
        Object handler = session.handler;
        Context context = getHandlerContext(handler);
        if (context == null) {
            throw new IOException("log handler context is unavailable");
        }
        String finalPath = makeCompressedDestination(
                gzipDestination, session.settings.format);
        String temporaryPath = finalPath + ".part";

        ParcelFileDescriptor sourceFd = null;
        ParcelFileDescriptor targetFd = null;
        InputStream input = null;
        OutputStream rawOutput = null;
        boolean committed = false;

        INTERNAL_HANDLER_IO.set(Boolean.TRUE);
        try {
            removeQuietly(handler, temporaryPath);

            sourceFd = (ParcelFileDescriptor) XposedHelpers.callMethod(
                    handler, "openFileDescriptor", sourcePath, "r");
            if (sourceFd == null) {
                throw new IOException("raw log descriptor is null: " + sourcePath);
            }
            InputStream sourceInput = new ParcelFileDescriptor.AutoCloseInputStream(sourceFd);
            sourceFd = null;
            if (isGzipPath(sourcePath)) {
                // Do not convert a zero-byte placeholder. Native archive can
                // complete normally; a zero-byte gzip is not a log.
                PushbackInputStream gzipProbe =
                        new PushbackInputStream(sourceInput, 2);
                input = gzipProbe;
                int first = gzipProbe.read();
                int second = first < 0 ? -1 : gzipProbe.read();
                if (first < 0) {
                    throw new IOException("gzip source is empty: " + sourcePath);
                } else if (first == 0x1f && second == 0x8b) {
                    gzipProbe.unread(new byte[] {(byte) first, (byte) second});
                    input = new GZIPInputStream(gzipProbe, 128 * 1024);
                } else {
                    throw new IOException("gzip source has invalid header: " + sourcePath);
                }
            } else {
                input = sourceInput;
            }

            targetFd = (ParcelFileDescriptor) XposedHelpers.callMethod(
                    handler, "openFileDescriptor", temporaryPath, "w");
            if (targetFd == null) {
                throw new IOException("archive target descriptor is null: " + temporaryPath);
            }
            rawOutput = new ParcelFileDescriptor.AutoCloseOutputStream(targetFd);
            targetFd = null;

            long totalBytes = isGzipPath(sourcePath)
                    ? -1L
                    : getHandlerSize(handler, sourcePath);
            CompressionEngine.Result result = CompressionEngine.compress(
                    context,
                    input,
                    totalBytes,
                    rawOutput,
                    session.settings,
                    session.progress);
            input = null;
            rawOutput = null;
            if (result.inputBytes == 0L) {
                throw new IOException("raw log is empty: " + sourcePath);
            }

            // Commit only after both input and encoder have closed. This also
            // supports recompressing a fallback gzip in place.
            removeQuietly(handler, finalPath);
            XposedHelpers.callMethod(handler, "renameTo", temporaryPath, finalPath);

            if (!sourcePath.equals(finalPath)) {
                removeQuietly(handler, sourcePath);
            }
            if (!isGzipPath(sourcePath)) {
                String intermediateGzip = sourcePath + ".gz";
                if (!intermediateGzip.equals(finalPath)) {
                    removeQuietly(handler, intermediateGzip);
                }
            }
            if (session.settings.format == CompressionEngine.Format.ZSTD) {
                if (!gzipDestination.equals(finalPath)) {
                    removeQuietly(handler, gzipDestination);
                }
                removeQuietly(handler, finalPath + ".gz");
            }

            session.finalPath = finalPath;
            committed = true;
            XposedBridge.log(
                    "QuickTest Log Zstd: archive encoded; format="
                            + session.settings.format.label
                            + "; level=" + session.settings.level()
                            + "; threads=" + session.settings.threads()
                            + "; inputBytes=" + result.inputBytes
                            + "; outputBytes=" + result.outputBytes
                            + "; nativeZstd=" + result.nativeZstd
                            + "; output=" + finalPath);
        } finally {
            closeQuietly(rawOutput);
            closeQuietly(input);
            closeQuietly(targetFd);
            closeQuietly(sourceFd);
            if (!committed) {
                removeQuietly(handler, temporaryPath);
            }
            INTERNAL_HANDLER_IO.remove();
        }
    }

    private static String stageArchiveSource(
            ArchiveSession session,
            String sourcePath,
            String gzipDestination) {
        Object handler = session == null ? null : session.handler;
        if (handler == null || sourcePath == null) {
            return null;
        }
        String finalPath = makeCompressedDestination(
                gzipDestination, session.settings.format);
        String stagedPath =
                finalPath
                        + ".source-"
                        + Long.toHexString(System.nanoTime())
                        + ".part";
        INTERNAL_HANDLER_IO.set(Boolean.TRUE);
        try {
            removeQuietly(handler, stagedPath);
            XposedHelpers.callMethod(
                    handler, "renameTo", sourcePath, stagedPath);
            if (!existsWithoutCreating(handler, stagedPath)
                    || getHandlerSize(handler, stagedPath) <= 0L) {
                return null;
            }
            session.stagedSourcePath = stagedPath;
            XposedBridge.log(
                    "QuickTest Log Zstd: manual source staged "
                            + sourcePath + " -> " + stagedPath
                            + "; bytes="
                            + getHandlerSize(handler, stagedPath));
            return stagedPath;
        } catch (Throwable failure) {
            XposedBridge.log(
                    "QuickTest Log Zstd: manual source staging failed: "
                            + failure);
            return null;
        } finally {
            INTERNAL_HANDLER_IO.remove();
        }
    }

    private static void startArchiveConversionAsync(
            final ArchiveSession session,
            final String sourcePath,
            final String gzipPath) {
        synchronized (session) {
            if (session.asynchronous) {
                return;
            }
            session.asynchronous = true;
        }
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                runArchiveConversion(session, sourcePath, gzipPath);
                completeAsyncArchive(session);
            }
        }, "QuickTest-Manual-Archive");
        worker.setDaemon(true);
        worker.start();
    }

    private static void startArchiveFinishAsync(final ArchiveSession session) {
        synchronized (session) {
            if (session.asynchronous) {
                return;
            }
            session.asynchronous = true;
        }
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                finishArchiveSynchronously(session);
                completeAsyncArchive(session);
            }
        }, "QuickTest-Manual-Archive");
        worker.setDaemon(true);
        worker.start();
    }

    private static void completeAsyncArchive(ArchiveSession session) {
        clearCrossThreadArchive(session);
        if (session.failure == null && !session.directSaved) {
            session.failure = new IOException(
                    "custom log compression ended without an archive");
        }
        if (session.failure != null) {
            XposedBridge.log(
                    "QuickTest Log Zstd: asynchronous manual archive failed: "
                            + session.failure);
            postCompressionFailure(session.failure);
            return;
        }
        XposedBridge.log(
                "QuickTest Log Zstd: manual archive committed asynchronously -> "
                        + session.finalPath);
    }

    private static void runArchiveConversion(
            ArchiveSession session, String sourcePath, String gzipPath) {
        if (session == null || session.handler == null) {
            return;
        }
        try {
            saveRawLogAsCompressed(session, sourcePath, gzipPath);
            synchronized (session) {
                session.directSaved = true;
            }
        } catch (Throwable conversionFailure) {
            session.failure = conversionFailure;
            XposedBridge.log(
                    "QuickTest Log Zstd: archive conversion failed: "
                            + conversionFailure);
        } finally {
            session.finished.countDown();
        }
    }

    private static void finishArchiveSynchronously(ArchiveSession session) {
        if (session == null || session.handler == null) {
            return;
        }
        String gzipPath = makeArchiveGzipDestination(session.destinationBase);
        try {
            String sourceToConvert = null;
            synchronized (session) {
                if (!session.directSaved
                        && session.failure == null
                        && !session.conversionScheduled
                        && session.sourcePath != null) {
                    session.conversionScheduled = true;
                    sourceToConvert = session.sourcePath;
                }
            }
            if (sourceToConvert != null) {
                runArchiveConversion(session, sourceToConvert, gzipPath);
                return;
            }

            long deadline = session.startedNanos + ARCHIVE_SESSION_MAX_NANOS;
            while (!session.directSaved
                    && session.failure == null
                    && System.nanoTime() < deadline) {
                if (session.conversionScheduled) {
                    // Once encoding has started, wait for the real commit
                    // without applying the source-discovery timeout. Large
                    // Pixel logs can legitimately take longer than 120 s.
                    session.finished.await();
                    return;
                }

                synchronized (session) {
                    if (session.sourcePath != null
                            && !session.conversionScheduled
                            && !session.directSaved) {
                        session.conversionScheduled = true;
                        sourceToConvert = session.sourcePath;
                    }
                }
                if (sourceToConvert != null) {
                    runArchiveConversion(session, sourceToConvert, gzipPath);
                    return;
                }

                // Compatibility fallback for a provider/native path that
                // completed gzip before reaching the Java handler hooks.
                if (existsWithoutCreating(session.handler, gzipPath)) {
                    synchronized (session) {
                        if (!session.conversionScheduled && !session.directSaved) {
                            session.conversionScheduled = true;
                            sourceToConvert = gzipPath;
                        }
                    }
                    if (sourceToConvert != null) {
                        runArchiveConversion(session, sourceToConvert, gzipPath);
                        return;
                    }
                }
                postArchiveStatus("Waiting for log rotate to finish...");
                try {
                    Thread.sleep(100L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    session.failure = interrupted;
                    return;
                }
            }
            if (!session.directSaved && session.failure == null) {
                session.failure = new IOException(
                        "timed out waiting for the native rotate source");
            }
        } catch (Throwable failure) {
            session.failure = failure;
        }
    }

    private static final class ArchiveProgressSink
            implements CompressionEngine.ProgressSink {
        final CompressionEngine.Settings settings;
        final String title;
        private long lastUiNanos = -1L;
        private long lastLogNanos = -1L;
        private boolean completedShown;

        ArchiveProgressSink(
                CompressionEngine.Settings settings, String title) {
            this.settings = settings;
            this.title = title;
        }

        @Override
        public void onProgress(
                String format,
                long completedBytes,
                long totalBytes,
                long elapsedNanos) {
            boolean completed =
                    totalBytes > 0L && completedBytes >= totalBytes;
            if (completed && completedShown) {
                return;
            }
            if (lastUiNanos < 0L
                    || elapsedNanos - lastUiNanos >= 250_000_000L
                    || completed) {
                lastUiNanos = elapsedNanos;
                String progress =
                        progressText(
                                completedBytes, totalBytes, elapsedNanos);
                postArchiveStatus(
                        "Compressing "
                                + format.toUpperCase(Locale.ROOT)
                                + "\n"
                                + progress);
                postCompressionStatus(
                        title,
                        settings,
                        format,
                        completedBytes,
                        totalBytes,
                        elapsedNanos);
            }
            if (lastLogNanos < 0L
                    || elapsedNanos - lastLogNanos >= 1_000_000_000L
                    || completed) {
                lastLogNanos = elapsedNanos;
                XposedBridge.log(
                        "QuickTest Log Zstd: archive " + format
                                + " progress "
                                + progressText(
                                        completedBytes,
                                        totalBytes,
                                        elapsedNanos));
            }
            completedShown = completed;
        }
    }

    private static String progressText(
            long completedBytes, long totalBytes, long elapsedNanos) {
        double seconds = Math.max(0.001d, elapsedNanos / 1_000_000_000.0d);
        double bytesPerSecond = completedBytes / seconds;
        String speed = formatBytes(bytesPerSecond) + "/s";
        if (totalBytes <= 0L) {
            return formatBytes(completedBytes) + " \u00b7 " + speed;
        }
        int percent = (int) Math.min(
                100L, completedBytes * 100L / Math.max(1L, totalBytes));
        long etaSeconds = bytesPerSecond <= 0.0d
                ? 0L
                : (long) Math.ceil(
                        Math.max(0L, totalBytes - completedBytes)
                                / bytesPerSecond);
        return percent + "% \u00b7 "
                + formatBytes(completedBytes) + " / " + formatBytes(totalBytes)
                + " \u00b7 " + speed
                + " \u00b7 ETA " + formatDuration(etaSeconds);
    }

    private static String formatBytes(double bytes) {
        if (bytes < 1024.0d) {
            return String.format(Locale.US, "%.0f B", bytes);
        }
        if (bytes < 1024.0d * 1024.0d) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0d);
        }
        if (bytes < 1024.0d * 1024.0d * 1024.0d) {
            return String.format(
                    Locale.US, "%.1f MB", bytes / (1024.0d * 1024.0d));
        }
        return String.format(
                Locale.US,
                "%.2f GB",
                bytes / (1024.0d * 1024.0d * 1024.0d));
    }

    private static String formatDuration(long seconds) {
        long minutes = seconds / 60L;
        long remainder = seconds % 60L;
        return String.format(Locale.US, "%02d:%02d", minutes, remainder);
    }

    private static void postCompressionStatus(
            final String title,
            final CompressionEngine.Settings settings,
            final String format,
            final long completedBytes,
            final long totalBytes,
            final long elapsedNanos) {
        final boolean completed =
                totalBytes > 0L && completedBytes >= totalBytes;
        final String text =
                title
                        + "\n"
                        + format.toUpperCase(Locale.ROOT)
                        + " L" + settings.level()
                        + " \u00b7 " + settings.threads()
                        + (settings.threads() == 1 ? " thread" : " threads")
                        + "\n"
                        + progressText(
                                completedBytes, totalBytes, elapsedNanos);
        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    long generation = ++compressionProgressGeneration;
                    Activity activity = foregroundActivity;
                    boolean displayed = false;
                    try {
                        if (activity != null && !activity.isFinishing()) {
                            View content = activity.findViewById(
                                    android.R.id.content);
                            if (content instanceof ViewGroup) {
                                ViewGroup parent = (ViewGroup) content;
                                View tagged = parent.findViewWithTag(
                                        COMPRESSION_PROGRESS_TAG);
                                TextView progressView;
                                if (tagged instanceof TextView) {
                                    progressView = (TextView) tagged;
                                } else {
                                    progressView = new TextView(activity);
                                    progressView.setTag(
                                            COMPRESSION_PROGRESS_TAG);
                                    progressView.setTextColor(0xffffffff);
                                    progressView.setTextSize(14.0f);
                                    progressView.setGravity(
                                            Gravity.START
                                                    | Gravity.CENTER_VERTICAL);
                                    int densityPadding = (int) (
                                            12.0f
                                                    * activity.getResources()
                                                            .getDisplayMetrics()
                                                            .density
                                                    + 0.5f);
                                    progressView.setPadding(
                                            densityPadding,
                                            densityPadding,
                                            densityPadding,
                                            densityPadding);
                                    progressView.setBackgroundColor(
                                            0xee202124);
                                    progressView.setElevation(
                                            12.0f
                                                    * activity.getResources()
                                                            .getDisplayMetrics()
                                                            .density);
                                    int margin = densityPadding;
                                    if (parent instanceof FrameLayout) {
                                        FrameLayout.LayoutParams params =
                                                new FrameLayout.LayoutParams(
                                                        ViewGroup.LayoutParams
                                                                .MATCH_PARENT,
                                                        ViewGroup.LayoutParams
                                                                .WRAP_CONTENT,
                                                        Gravity.BOTTOM);
                                        params.setMargins(
                                                margin, margin, margin, margin);
                                        parent.addView(progressView, params);
                                    } else {
                                        parent.addView(
                                                progressView,
                                                new ViewGroup.LayoutParams(
                                                        ViewGroup.LayoutParams
                                                                .MATCH_PARENT,
                                                        ViewGroup.LayoutParams
                                                                .WRAP_CONTENT));
                                    }
                                }
                                progressView.setText(text);
                                progressView.setVisibility(View.VISIBLE);
                                displayed = true;
                                if (completed) {
                                    final TextView finishedView = progressView;
                                    final long finishedGeneration = generation;
                                    progressView.postDelayed(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (compressionProgressGeneration
                                                    == finishedGeneration) {
                                                finishedView.setVisibility(
                                                        View.GONE);
                                            }
                                        }
                                    }, 1800L);
                                }
                            }
                        }
                    } catch (Throwable overlayFailure) {
                        XposedBridge.log(
                                "QuickTest Log Zstd: progress overlay failed: "
                                        + overlayFailure);
                    }
                    if (!displayed) {
                        Context context = currentApplicationContext();
                        if (context != null) {
                            if (compressionProgressToast == null) {
                                compressionProgressToast = Toast.makeText(
                                        context, text, Toast.LENGTH_SHORT);
                            } else {
                                compressionProgressToast.setText(text);
                            }
                            compressionProgressToast.show();
                        }
                    }
                }
            });
        } catch (Throwable failure) {
            XposedBridge.log(
                    "QuickTest Log Zstd: progress UI post failed: " + failure);
        }
    }

    private static void postCompressionFailure(final Throwable failure) {
        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    ++compressionProgressGeneration;
                    String detail = failure == null
                            ? "Unknown error"
                            : failure.getClass().getSimpleName()
                                    + ": " + failure.getMessage();
                    String text = "Log compression failed\n" + detail;
                    Activity activity = foregroundActivity;
                    boolean displayed = false;
                    if (activity != null && !activity.isFinishing()) {
                        View content = activity.findViewById(android.R.id.content);
                        if (content instanceof ViewGroup) {
                            View tagged = ((ViewGroup) content).findViewWithTag(
                                    COMPRESSION_PROGRESS_TAG);
                            if (tagged instanceof TextView) {
                                final TextView progressView = (TextView) tagged;
                                progressView.setText(text);
                                progressView.setVisibility(View.VISIBLE);
                                progressView.postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        progressView.setVisibility(View.GONE);
                                    }
                                }, 5000L);
                                displayed = true;
                            }
                        }
                    }
                    if (!displayed) {
                        Context context = currentApplicationContext();
                        if (context != null) {
                            Toast.makeText(
                                    context, text, Toast.LENGTH_LONG).show();
                        }
                    }
                }
            });
        } catch (Throwable ignored) {
            // The LSPosed log still contains the full failure.
        }
    }

    private static void postArchiveStatus(final String text) {
        final ClassLoader classLoader = targetClassLoader;
        if (classLoader == null) {
            return;
        }
        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Class<?> activityClass = XposedHelpers.findClass(
                                "com.qtrun.nsg.AdvancedActivity", classLoader);
                        Object current = XposedHelpers.getStaticObjectField(
                                activityClass, "M");
                        if (!(current instanceof Activity)) {
                            return;
                        }
                        Activity activity = (Activity) current;
                        int identifier = activity.getResources().getIdentifier(
                                "wait_progress_tips",
                                "id",
                                activity.getPackageName());
                        if (identifier == 0) {
                            return;
                        }
                        Object view = activity.findViewById(identifier);
                        if (view instanceof TextView) {
                            ((TextView) view).setText(text);
                        }
                    } catch (Throwable ignored) {
                        // The original waiting layout remains available.
                    }
                }
            });
        } catch (Throwable ignored) {
            // UI updates are optional; compression remains synchronous.
        }
    }

    private static ArchiveSession getActiveArchiveSession() {
        ArchiveSession session = ACTIVE_ARCHIVE.get();
        if (session != null) {
            return session;
        }
        session = crossThreadArchive;
        if (session == null) {
            return null;
        }
        if (!session.conversionScheduled
                && System.nanoTime() - session.startedNanos
                        > ARCHIVE_SESSION_MAX_NANOS) {
            clearCrossThreadArchive(session);
            return null;
        }
        return session;
    }

    private static void clearCrossThreadArchive(ArchiveSession session) {
        if (crossThreadArchive == session) {
            crossThreadArchive = null;
        }
    }

    private static boolean existsWithoutCreating(Object handler, String path) {
        try {
            Object result = XposedHelpers.callMethod(handler, "exists", path);
            return Boolean.TRUE.equals(result);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String makeArchiveGzipDestination(String destinationBase) {
        if (destinationBase == null || destinationBase.length() == 0) {
            return "/logs/test.log.gz";
        }
        int slash = destinationBase.lastIndexOf('/');
        String parent = slash >= 0 ? destinationBase.substring(0, slash) : "";
        String name = slash >= 0 ? destinationBase.substring(slash + 1) : destinationBase;
        return parent + "/test_" + name + ".log.gz";
    }

    private static String makeCompressedDestination(
            String destination, CompressionEngine.Format format) {
        String lower = destination.toLowerCase(Locale.ROOT);
        if (format == CompressionEngine.Format.GZIP) {
            if (lower.endsWith(".gz")) {
                return destination;
            }
            if (lower.endsWith(".zst")) {
                return destination.substring(0, destination.length() - 4) + ".gz";
            }
            if (lower.endsWith(".zstd")) {
                return destination.substring(0, destination.length() - 5) + ".gz";
            }
            return destination + ".gz";
        }
        if (lower.endsWith(".gz")) {
            return destination.substring(0, destination.length() - 3)
                    + CompressionEngine.Format.ZSTD.extension;
        }
        if (lower.endsWith(".zst") || lower.endsWith(".zstd")) {
            return destination;
        }
        return destination + CompressionEngine.Format.ZSTD.extension;
    }

    private static long getHandlerSize(Object handler, String path) {
        try {
            Object result = XposedHelpers.callMethod(handler, "size", path);
            return result instanceof Number ? ((Number) result).longValue() : -1L;
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static void removeQuietly(Object handler, String path) {
        if (handler == null || path == null) {
            return;
        }
        try {
            XposedHelpers.callMethod(handler, "remove", path);
        } catch (Throwable ignored) {
            // Missing stale or temporary document.
        }
    }

    private static Context getHandlerContext(Object handler) {
        if (handler == null) {
            return null;
        }
        try {
            Object context = XposedHelpers.getObjectField(handler, "b");
            return context instanceof Context ? (Context) context : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean hasZstdMagic(PushbackInputStream stream) throws IOException {
        byte[] header = new byte[4];
        int count = 0;
        IOException readFailure = null;
        try {
            while (count < header.length) {
                int read = stream.read(header, count, header.length - count);
                if (read < 0) {
                    break;
                }
                if (read > 0) {
                    count += read;
                }
            }
        } catch (IOException e) {
            readFailure = e;
        } finally {
            if (count > 0) {
                stream.unread(header, 0, count);
            }
        }
        if (readFailure != null) {
            throw readFailure;
        }
        return count == 4
                && (header[0] & 0xff) == 0x28
                && (header[1] & 0xff) == 0xb5
                && (header[2] & 0xff) == 0x2f
                && (header[3] & 0xff) == 0xfd;
    }

    private static int readFully(InputStream stream, byte[] target) throws IOException {
        int count = 0;
        while (count < target.length) {
            int read = stream.read(target, count, target.length - count);
            if (read < 0) {
                break;
            }
            if (read > 0) {
                count += read;
            }
        }
        return count;
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {
                // Cleanup only.
            }
        }
    }

    private static boolean isZstdDocument(ContentResolver resolver, Uri uri) {
        String name = null;
        Cursor cursor = null;
        try {
            cursor = resolver.query(uri, null, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex("_display_name");
                if (index >= 0) {
                    name = cursor.getString(index);
                }
            }
        } catch (Throwable ignored) {
            // URI and MIME checks below cover providers without metadata.
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                    // Provider-specific close failure.
                }
            }
        }

        if (hasZstdSuffix(name) || hasZstdSuffix(uri.getLastPathSegment())) {
            return true;
        }

        try {
            String mime = resolver.getType(uri);
            return "application/zstd".equalsIgnoreCase(mime)
                    || "application/x-zstd".equalsIgnoreCase(mime)
                    || "application/zstandard".equalsIgnoreCase(mime);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hasZstdSuffix(String value) {
        if (value == null) {
            return false;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.endsWith(".zst") || lower.endsWith(".zstd");
    }
}
