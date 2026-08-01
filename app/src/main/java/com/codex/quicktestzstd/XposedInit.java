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
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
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
 * Adds transparent rapidgzip/Zstandard log reading and configurable archive
 * compression to QuickTest releases with the Arch logging runtime.
 */
public final class XposedInit
        implements IXposedHookLoadPackage, IXposedHookZygoteInit {
    private static final String TARGET_PACKAGE = "com.qtrun.QuickTest";
    private static final String ARCHIVE_EXTRA = "quicktest_zstd_archive_session";
    private static final String SAVE_TOAST_PATH_EXTRA =
            "quicktest_zstd_save_toast_path";
    private static final String SAVE_TOAST_SESSION_EXTRA =
            "quicktest_zstd_save_toast_session";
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
    private static final Map<Class<?>, HandlerAccess> handlerAccessByClass =
            new HashMap<Class<?>, HandlerAccess>();
    private static final Set<Method> hookedHandlerMethods =
            new HashSet<Method>();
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

    /** Runtime-resolved LogFileHandler contract; no obfuscated class is named. */
    private static final class HandlerAccess {
        final Field context;
        final Method exists;
        final Method openFileDescriptor;
        final Method remove;
        final Method renameTo;
        final Method size;

        HandlerAccess(
                Field context,
                Method exists,
                Method openFileDescriptor,
                Method remove,
                Method renameTo,
                Method size) {
            this.context = context;
            this.exists = exists;
            this.openFileDescriptor = openFileDescriptor;
            this.remove = remove;
            this.renameTo = renameTo;
            this.size = size;
        }
    }

    /** Runtime-resolved AndroidX Preference graph for the Experiment screen. */
    private static final class PreferenceUi {
        final Object fragment;
        final Object manager;
        final Object screen;
        final Context context;
        final ArrayList<Object> children;
        final Class<?> preferenceClass;
        final Method findPreference;
        final Method attachManager;
        final Field parent;
        final Field recycler;

        PreferenceUi(
                Object fragment,
                Object manager,
                Object screen,
                Context context,
                ArrayList<Object> children,
                Class<?> preferenceClass,
                Method findPreference,
                Method attachManager,
                Field parent,
                Field recycler) {
            this.fragment = fragment;
            this.manager = manager;
            this.screen = screen;
            this.context = context;
            this.children = children;
            this.preferenceClass = preferenceClass;
            this.findPreference = findPreference;
            this.attachManager = attachManager;
            this.parent = parent;
            this.recycler = recycler;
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
        installDecodedGzipNameHook(lpparam.classLoader);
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
     * native reader. Decode gzip/zstd before that copy and always restore probe
     * bytes so a failed type check never consumes the file header.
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
                                    || result instanceof RapidGzipInputStream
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
                            PushbackInputStream probe =
                                    new PushbackInputStream((InputStream) result, 4);
                            boolean zstdMagicMatch;
                            boolean gzipMagicMatch;
                            try {
                                zstdMagicMatch = hasZstdMagic(probe);
                                gzipMagicMatch = hasGzipMagic(probe);
                            } catch (Throwable t) {
                                param.setResult(probe);
                                XposedBridge.log(
                                        "QuickTest Log Compression: read probe failed, "
                                                + "stream restored: " + t);
                                return;
                            }

                            // Magic handles normal archives without querying the
                            // provider twice for every unrelated stream QuickTest opens.
                            boolean zstdMetadataMatch = false;
                            boolean gzipMetadataMatch = false;
                            if (!zstdMagicMatch && !gzipMagicMatch) {
                                zstdMetadataMatch = isZstdDocument(resolver, uri);
                                if (!zstdMetadataMatch) {
                                    gzipMetadataMatch = isGzipDocument(resolver, uri);
                                }
                            }

                            boolean decodeZstd = zstdMagicMatch
                                    || (!gzipMagicMatch && zstdMetadataMatch);
                            boolean decodeGzip = gzipMagicMatch
                                    || (!zstdMagicMatch && gzipMetadataMatch);
                            if (!decodeZstd && !decodeGzip) {
                                param.setResult(probe);
                                return;
                            }

                            if (decodeZstd) {
                                try {
                                    param.setResult(
                                            CompressionEngine.openZstdInputStream(
                                                    currentApplicationContext(),
                                                    probe));
                                    XposedBridge.log(
                                            "QuickTest Log Compression: zstd decoding " + uri
                                                    + " metadata=" + zstdMetadataMatch
                                                    + " magic=" + zstdMagicMatch);
                                } catch (Throwable t) {
                                    param.setResult(probe);
                                    XposedBridge.log(
                                            "QuickTest Log Compression: zstd decoder setup "
                                                    + "failed, stream restored: " + t);
                                }
                                return;
                            }

                            openRapidGzipStream(param, resolver, uri, probe,
                                    gzipMetadataMatch, gzipMagicMatch);
                        }
                    });
            XposedBridge.log(
                    "QuickTest Log Compression: rapidgzip/zstd read hook installed");
        } catch (Throwable t) {
            XposedBridge.log(
                    "QuickTest Log Compression: read hook installation failed: " + t);
        }
    }

    private static void openRapidGzipStream(
            XC_MethodHook.MethodHookParam param,
            ContentResolver resolver,
            Uri uri,
            PushbackInputStream original,
            boolean metadataMatch,
            boolean magicMatch) {
        ParcelFileDescriptor descriptor = null;
        try {
            descriptor = resolver.openFileDescriptor(uri, "r");
            if (descriptor == null) {
                throw new IOException("gzip document descriptor is null");
            }
            Context context = currentApplicationContext();
            int workers = CompressionEngine.readRapidGzipThreads(context);
            RapidGzipInputStream stream = RapidGzipInputStream.open(
                    context,
                    moduleApkPath,
                    descriptor.getFd(),
                    workers);
            closeQuietly(descriptor);
            descriptor = null;
            closeQuietly(original);
            param.setResult(stream);
            XposedBridge.log(
                    "QuickTest Log Compression: rapidgzip "
                            + RapidGzipInputStream.version()
                            + " decoding " + uri
                            + "; workers=" + (workers == 0 ? "auto" : workers)
                            + "; metadata=" + metadataMatch
                            + "; magic=" + magicMatch);
        } catch (Throwable rapidFailure) {
            closeQuietly(descriptor);
            try {
                param.setResult(new GZIPInputStream(original, 128 * 1024));
                XposedBridge.log(
                        "QuickTest Log Compression: rapidgzip setup failed; "
                                + "Java gzip fallback active for " + uri
                                + ": " + rapidFailure);
            } catch (Throwable fallbackFailure) {
                param.setResult(original);
                XposedBridge.log(
                        "QuickTest Log Compression: gzip decoder setup failed, "
                                + "stream restored: rapidgzip=" + rapidFailure
                                + "; java=" + fallbackFailure);
            }
        }
    }

    /**
     * QuickTest copies the ContentResolver stream into a socket and passes the
     * source URI to its native reader. Once this module has decoded GZIP in the
     * stream hook, hide only the internal GZIP suffix so native openFile does
     * not try to decompress the plain socket bytes a second time. The UI keeps
     * the original display name separately.
     */
    private static void installDecodedGzipNameHook(ClassLoader classLoader) {
        try {
            Class<?> serviceClass = XposedHelpers.findClass(
                    "com.qtrun.sys.TestService", classLoader);
            XposedHelpers.findAndHookMethod(
                    serviceClass,
                    "openFile",
                    ParcelFileDescriptor.class,
                    String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args.length < 2
                                    || !(param.args[1] instanceof String)) {
                                return;
                            }
                            String original = (String) param.args[1];
                            String decoded = DecodedGzipName.forNativeReader(original);
                            if (decoded == null) {
                                return;
                            }
                            param.args[1] = decoded;
                            XposedBridge.log(
                                    "QuickTest Log Compression: native reader receives "
                                            + "decoded GZIP as plain log; source="
                                            + original + "; internal=" + decoded);
                        }
                    });
            XposedBridge.log(
                    "QuickTest Log Compression: decoded GZIP native-name hook installed");
        } catch (Throwable failure) {
            XposedBridge.log(
                    "QuickTest Log Compression: decoded GZIP native-name hook failed: "
                            + failure);
        }
    }

    private static void installExperimentSwitchHook(ClassLoader classLoader) {
        try {
            Class<?> fragmentBase = findPreferenceFragmentBase(classLoader);
            Method inflateMethod = findUniqueInstanceMethod(
                    fragmentBase, void.class, int.class, String.class);
            XposedBridge.hookMethod(
                    inflateMethod,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.args.length == 0
                                    || !(param.args[0] instanceof Integer)) {
                                return;
                            }
                            try {
                                PreferenceUi ui = resolvePreferenceUi(
                                        param.thisObject);
                                if (isExperimentPreferenceResource(
                                        ui.context,
                                        ((Integer) param.args[0]).intValue())) {
                                    addExperimentSwitch(ui);
                                }
                            } catch (Throwable failure) {
                                XposedBridge.log(
                                        "QuickTest Log Zstd: Experiment runtime "
                                                + "resolution failed: " + failure);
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
            Context context, int resourceId) {
        try {
            return context != null
                    && "pref_experiment".equals(
                            context.getResources().getResourceEntryName(resourceId));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Class<?> findPreferenceFragmentBase(ClassLoader classLoader)
            throws IOException {
        ArrayList<String> names = new ArrayList<String>();
        names.add("androidx.preference.PreferenceFragmentCompat");
        for (char letter = 'a'; letter <= 'z'; letter++) {
            names.add("androidx.preference." + letter);
            for (char digit = '0'; digit <= '9'; digit++) {
                names.add("androidx.preference." + letter + digit);
            }
        }
        try {
            Object pathList = XposedHelpers.getObjectField(
                    classLoader, "pathList");
            Object dexElements = XposedHelpers.getObjectField(
                    pathList, "dexElements");
            int elementCount = Array.getLength(dexElements);
            for (int index = 0; index < elementCount; index++) {
                Object element = Array.get(dexElements, index);
                Object dexFile = XposedHelpers.getObjectField(
                        element, "dexFile");
                if (dexFile == null) {
                    continue;
                }
                Object value = XposedHelpers.callMethod(dexFile, "entries");
                if (!(value instanceof Enumeration)) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Enumeration<Object> entries = (Enumeration<Object>) value;
                while (entries.hasMoreElements()) {
                    Object entry = entries.nextElement();
                    if (entry instanceof String
                            && ((String) entry).startsWith(
                                    "androidx.preference.")
                            && !names.contains(entry)) {
                        names.add((String) entry);
                    }
                }
            }
        } catch (Throwable failure) {
            XposedBridge.log(
                    "QuickTest Log Zstd: class-loader DEX enumeration "
                            + "unavailable; using structural name probes: "
                            + failure);
        }

        Class<?> preferenceClass;
        Class<?> recyclerClass;
        try {
            preferenceClass = Class.forName(
                    "androidx.preference.Preference", false, classLoader);
            recyclerClass = Class.forName(
                    "androidx.recyclerview.widget.RecyclerView",
                    false,
                    classLoader);
        } catch (ClassNotFoundException failure) {
            throw new IOException("AndroidX Preference runtime is missing", failure);
        }

        Class<?> result = null;
        for (String name : names) {
            Class<?> candidate;
            try {
                candidate = Class.forName(name, false, classLoader);
            } catch (ClassNotFoundException ignored) {
                continue;
            } catch (LinkageError ignored) {
                continue;
            }
            if (!hasDeclaredInstanceMethod(
                            candidate, void.class, int.class, String.class)
                    || !hasDeclaredInstanceMethod(
                            candidate, preferenceClass, String.class)
                    || !hasInstanceFieldOfExactType(candidate, recyclerClass)) {
                continue;
            }
            if (result != null && result != candidate) {
                throw new IOException(
                        "multiple PreferenceFragment candidates: "
                                + result.getName() + ", " + candidate.getName());
            }
            result = candidate;
        }
        if (result == null) {
            throw new IOException("PreferenceFragment runtime class not found");
        }
        XposedBridge.log(
                "QuickTest Log Zstd: PreferenceFragment resolved dynamically: "
                        + result.getName());
        return result;
    }

    private static PreferenceUi resolvePreferenceUi(Object fragment)
            throws Throwable {
        if (fragment == null) {
            throw new IOException("PreferenceFragment instance is null");
        }
        ClassLoader classLoader = fragment.getClass().getClassLoader();
        Class<?> preferenceClass = Class.forName(
                "androidx.preference.Preference", false, classLoader);
        Class<?> preferenceGroupClass = Class.forName(
                "androidx.preference.PreferenceGroup", false, classLoader);
        Class<?> preferenceScreenClass = Class.forName(
                "androidx.preference.PreferenceScreen", false, classLoader);
        Class<?> recyclerClass = Class.forName(
                "androidx.recyclerview.widget.RecyclerView",
                false,
                classLoader);

        Object manager = null;
        Object screen = null;
        Field managerField = null;
        Field screenField = null;
        for (Field field : allInstanceFields(fragment.getClass())) {
            if (!field.getType().getName().startsWith(
                    "androidx.preference.")) {
                continue;
            }
            field.setAccessible(true);
            Object candidate = field.get(fragment);
            if (candidate == null) {
                continue;
            }
            Field candidateScreen = findOnlyInstanceFieldOfExactType(
                    candidate.getClass(), preferenceScreenClass, false);
            if (candidateScreen == null) {
                continue;
            }
            Object candidateScreenValue = candidateScreen.get(candidate);
            if (candidateScreenValue == null) {
                continue;
            }
            if (manager != null && manager != candidate) {
                throw new IOException(
                        "multiple live PreferenceManager candidates: "
                                + managerField + ", " + field);
            }
            manager = candidate;
            screen = candidateScreenValue;
            managerField = field;
            screenField = candidateScreen;
        }
        if (manager == null || screen == null) {
            throw new IOException("live PreferenceManager/PreferenceScreen not found");
        }

        Field contextField = findOnlyInstanceFieldOfExactType(
                manager.getClass(), Context.class, true);
        Object contextValue = contextField.get(manager);
        if (!(contextValue instanceof Context)) {
            throw new IOException("PreferenceManager Context is null");
        }
        Context context = (Context) contextValue;

        Field childrenField = findUniqueDeclaredInstanceField(
                preferenceGroupClass, ArrayList.class);
        Object childrenValue = childrenField.get(screen);
        if (!(childrenValue instanceof ArrayList)) {
            throw new IOException("PreferenceGroup child list is null");
        }
        @SuppressWarnings("unchecked")
        ArrayList<Object> children = (ArrayList<Object>) childrenValue;
        for (Object child : children) {
            if (!preferenceClass.isInstance(child)) {
                throw new IOException(
                        "PreferenceGroup child has unexpected type: "
                                + (child == null
                                        ? "null" : child.getClass().getName()));
            }
        }

        Method findPreference = findUniqueInstanceMethod(
                fragment.getClass(), preferenceClass, String.class);
        Method attachManager = findUniqueInstanceMethod(
                preferenceClass, void.class, managerField.getType());
        Field parent = findOnlyInstanceFieldOfExactType(
                preferenceClass, preferenceGroupClass, true);
        Field recycler = findOnlyInstanceFieldOfExactType(
                fragment.getClass(), recyclerClass, false);

        XposedBridge.log(
                "QuickTest Log Zstd: Preference graph resolved dynamically; "
                        + "manager=" + managerField.getName()
                        + "; screen=" + screenField.getName()
                        + "; children=" + childrenField.getName()
                        + "; find=" + findPreference.getName()
                        + "; attach=" + attachManager.getName()
                        + "; parent=" + parent.getName()
                        + "; recycler="
                        + (recycler == null ? "none" : recycler.getName()));
        return new PreferenceUi(
                fragment,
                manager,
                screen,
                context,
                children,
                preferenceClass,
                findPreference,
                attachManager,
                parent,
                recycler);
    }

    private static void setTwoStateChecked(Object preference, boolean checked)
            throws Throwable {
        Class<?> twoStateClass = Class.forName(
                "androidx.preference.TwoStatePreference",
                false,
                preference.getClass().getClassLoader());
        Method setter = findUniqueDeclaredInstanceMethod(
                twoStateClass, void.class, boolean.class);
        invokeMethod(setter, preference, Boolean.valueOf(checked));
        XposedBridge.log(
                "QuickTest Log Zstd: TwoState setter resolved dynamically: "
                        + setter.getName());
    }

    private static void configureListPreference(
            Object preference,
            String[] entries,
            String[] values,
            String currentValue) throws Throwable {
        Class<?> listClass = preference.getClass();
        ArrayList<Field> arrays = new ArrayList<Field>();
        ArrayList<Field> strings = new ArrayList<Field>();
        for (Field field : listClass.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            field.setAccessible(true);
            if (field.getType() == CharSequence[].class) {
                arrays.add(field);
            } else if (field.getType() == String.class) {
                strings.add(field);
            }
        }
        if (arrays.size() != 2 || strings.size() != 2) {
            throw new IOException(
                    "unexpected ListPreference layout: arrays="
                            + arrays.size() + "; strings=" + strings.size());
        }

        Method findIndex = findUniqueDeclaredInstanceMethod(
                listClass, int.class, String.class);
        Field valueArray = null;
        Field entryArray = null;
        for (int index = 0; index < arrays.size(); index++) {
            Field candidateValue = arrays.get(index);
            Field candidateEntry = arrays.get(1 - index);
            candidateValue.set(preference, values);
            candidateEntry.set(preference, entries);
            Object result = invokeMethod(
                    findIndex, preference, values[0]);
            if (result instanceof Integer
                    && ((Integer) result).intValue() == 0) {
                if (valueArray != null) {
                    throw new IOException(
                            "ListPreference value array is ambiguous");
                }
                valueArray = candidateValue;
                entryArray = candidateEntry;
            }
        }
        if (valueArray == null || entryArray == null) {
            throw new IOException("ListPreference value array was not identified");
        }
        valueArray.set(preference, values);
        entryArray.set(preference, entries);

        Method setValue = findUniqueDeclaredInstanceMethod(
                listClass, void.class, String.class);
        invokeMethod(setValue, preference, currentValue);
        Field valueField = null;
        Field formatField = null;
        for (Field field : strings) {
            Object value = field.get(preference);
            if (currentValue.equals(value)) {
                if (valueField != null) {
                    throw new IOException(
                            "ListPreference value field is ambiguous");
                }
                valueField = field;
            } else {
                formatField = field;
            }
        }
        if (valueField == null || formatField == null) {
            throw new IOException("ListPreference String fields were not identified");
        }
        formatField.set(preference, "%s");
        XposedBridge.log(
                "QuickTest Log Zstd: ListPreference resolved dynamically; "
                        + "entries=" + entryArray.getName()
                        + "; values=" + valueArray.getName()
                        + "; value=" + valueField.getName()
                        + "; format=" + formatField.getName()
                        + "; findIndex=" + findIndex.getName()
                        + "; setValue=" + setValue.getName());
    }

    private static ArrayList<Field> allInstanceFields(Class<?> start) {
        ArrayList<Field> result = new ArrayList<Field>();
        for (Class<?> cursor = start;
                cursor != null && cursor != Object.class;
                cursor = cursor.getSuperclass()) {
            for (Field field : cursor.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) {
                    result.add(field);
                }
            }
        }
        return result;
    }

    private static Field findOnlyInstanceFieldOfExactType(
            Class<?> start, Class<?> type, boolean required) throws IOException {
        Field result = null;
        for (Field field : allInstanceFields(start)) {
            if (field.getType() != type) {
                continue;
            }
            if (result != null) {
                throw new IOException(
                        "multiple " + type.getName() + " fields in "
                                + start.getName() + ": " + result + ", " + field);
            }
            field.setAccessible(true);
            result = field;
        }
        if (required && result == null) {
            throw new IOException(
                    type.getName() + " field not found in " + start.getName());
        }
        return result;
    }

    private static Field findUniqueDeclaredInstanceField(
            Class<?> type, Class<?> fieldType) throws IOException {
        Field result = null;
        for (Field field : type.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())
                    || field.getType() != fieldType) {
                continue;
            }
            if (result != null) {
                throw new IOException(
                        "multiple declared " + fieldType.getName()
                                + " fields in " + type.getName());
            }
            field.setAccessible(true);
            result = field;
        }
        if (result == null) {
            throw new IOException(
                    "declared " + fieldType.getName()
                            + " field not found in " + type.getName());
        }
        return result;
    }

    private static boolean hasInstanceFieldOfExactType(
            Class<?> start, Class<?> type) {
        for (Field field : allInstanceFields(start)) {
            if (field.getType() == type) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasDeclaredInstanceMethod(
            Class<?> type,
            Class<?> returnType,
            Class<?>... parameterTypes) {
        try {
            findUniqueDeclaredInstanceMethod(
                    type, returnType, parameterTypes);
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static Method findUniqueDeclaredInstanceMethod(
            Class<?> type,
            Class<?> returnType,
            Class<?>... parameterTypes) throws IOException {
        Method result = null;
        for (Method method : type.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers())
                    || method.getReturnType() != returnType
                    || !sameParameters(
                            method.getParameterTypes(), parameterTypes)) {
                continue;
            }
            if (result != null) {
                throw new IOException(
                        "multiple methods matching "
                                + methodDescriptor(returnType, parameterTypes)
                                + " in " + type.getName());
            }
            method.setAccessible(true);
            result = method;
        }
        if (result == null) {
            throw new IOException(
                    "method " + methodDescriptor(returnType, parameterTypes)
                            + " not found in " + type.getName());
        }
        return result;
    }

    private static Method findUniqueInstanceMethod(
            Class<?> start,
            Class<?> returnType,
            Class<?>... parameterTypes) throws IOException {
        Method result = null;
        for (Class<?> cursor = start;
                cursor != null && cursor != Object.class;
                cursor = cursor.getSuperclass()) {
            for (Method method : cursor.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers())
                        || method.getReturnType() != returnType
                        || !sameParameters(
                                method.getParameterTypes(), parameterTypes)) {
                    continue;
                }
                if (result != null
                        && !result.getName().equals(method.getName())) {
                    throw new IOException(
                            "multiple methods matching "
                                    + methodDescriptor(returnType, parameterTypes)
                                    + " in " + start.getName());
                }
                if (result == null) {
                    method.setAccessible(true);
                    result = method;
                }
            }
        }
        if (result == null) {
            throw new IOException(
                    "method " + methodDescriptor(returnType, parameterTypes)
                            + " not found in " + start.getName());
        }
        return result;
    }

    private static boolean sameParameters(
            Class<?>[] actual, Class<?>[] expected) {
        if (actual.length != expected.length) {
            return false;
        }
        for (int index = 0; index < actual.length; index++) {
            if (actual[index] != expected[index]) {
                return false;
            }
        }
        return true;
    }

    private static String methodDescriptor(
            Class<?> returnType, Class<?>[] parameters) {
        StringBuilder result = new StringBuilder("(");
        for (int index = 0; index < parameters.length; index++) {
            if (index > 0) {
                result.append(',');
            }
            result.append(parameters[index].getName());
        }
        return result.append(")->").append(returnType.getName()).toString();
    }

    private static Object invokeMethod(
            Method method, Object receiver, Object... arguments)
            throws Throwable {
        try {
            return method.invoke(receiver, arguments);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            throw cause == null ? failure : cause;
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

            XposedHelpers.findAndHookMethod(
                    serviceClass,
                    "setLogFileHandler",
                    Object.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args.length > 0 && param.args[0] != null) {
                                logFileHandler = param.args[0];
                                installHandlerHooks(param.args[0]);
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

            XposedBridge.log("QuickTest Log Zstd: archive hooks installed");
        } catch (Throwable t) {
            XposedBridge.log(
                    "QuickTest Log Zstd: archive hook installation failed: " + t);
        }
    }

    private static void installHandlerHooks(Object handler) {
        if (handler == null) {
            return;
        }
        Class<?> handlerClass = handler.getClass();
        synchronized (RENAME_HOOK_LOCK) {
            try {
                final HandlerAccess access = getHandlerAccess(handlerClass);
                if (hookedHandlerMethods.add(access.exists)) {
                    XposedBridge.hookMethod(
                            access.exists,
                            new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(
                                        MethodHookParam param) {
                                    ArchiveSession session =
                                            getActiveArchiveSession();
                                    if (session == null
                                            || Boolean.TRUE.equals(
                                                    INTERNAL_HANDLER_IO.get())
                                            || param.args.length == 0
                                            || !(param.args[0] instanceof String)) {
                                        return;
                                    }

                                    String path = (String) param.args[0];
                                    if (!Boolean.TRUE.equals(param.getResult())
                                            || !isRawArchiveSource(
                                                    path,
                                                    session.destinationBase)
                                            || getHandlerSize(
                                                    param.thisObject, path) <= 0L) {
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
                                            "QuickTest Log Zstd: bypass native gzip "
                                                    + "for raw source " + path
                                                    + "; thread="
                                                    + Thread.currentThread().getName());
                                }
                            });
                }
                if (hookedHandlerMethods.add(access.renameTo)) {
                    XposedBridge.hookMethod(
                            access.renameTo,
                            new XC_MethodHook() {
                                @Override
                                protected void beforeHookedMethod(
                                        MethodHookParam param) throws Throwable {
                                    handleArchiveRename(param);
                                }
                            });
                }
                XposedBridge.log(
                        "QuickTest Log Zstd: handler contract resolved from "
                                + handlerClass.getName()
                                + "; owner="
                                + access.exists.getDeclaringClass().getName()
                                + "; context=" + access.context.getName());
            } catch (Throwable failure) {
                XposedBridge.log(
                        "QuickTest Log Zstd: handler contract resolution failed for "
                                + handlerClass.getName() + ": " + failure);
            }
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
                            ArchiveSession session = getActiveArchiveSession();
                            if (session == null
                                    || !session.settings.replacesNativeGzip()) {
                                return;
                            }
                            String expectedGzipPath = makeArchiveGzipDestination(
                                    session.destinationBase);
                            String expectedFinalPath = session.finalPath;
                            if (expectedFinalPath == null) {
                                expectedFinalPath = makeCompressedDestination(
                                        expectedGzipPath,
                                        session.settings.format);
                            }
                            Object[] values = (Object[]) param.args[1];
                            for (int i = 0; i < values.length; i++) {
                                if (values[i] instanceof String) {
                                    String value = (String) values[i];
                                    String displayPath =
                                            ArchiveDisplayName.forActiveSave(
                                                    value,
                                                    expectedGzipPath,
                                                    expectedFinalPath,
                                                    session.settings.format
                                                            == CompressionEngine.Format.ZSTD);
                                    if (displayPath != null) {
                                        values[i] = displayPath;
                                        param.setObjectExtra(
                                                SAVE_TOAST_PATH_EXTRA,
                                                displayPath);
                                        param.setObjectExtra(
                                                SAVE_TOAST_SESSION_EXTRA,
                                                session);
                                    }
                                }
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object path = param.getObjectExtra(
                                    SAVE_TOAST_PATH_EXTRA);
                            Object sessionExtra = param.getObjectExtra(
                                    SAVE_TOAST_SESSION_EXTRA);
                            ArchiveSession session = sessionExtra
                                            instanceof ArchiveSession
                                    ? (ArchiveSession) sessionExtra
                                    : null;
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
    private static void addExperimentSwitch(PreferenceUi ui) {
        try {
            PreferenceFields preferenceFields = resolvePreferenceFields(
                    ui);

            boolean changed = false;
            changed |= addSwitchPreference(
                    ui,
                    preferenceFields,
                    CompressionEngine.PREF_ZSTD,
                    "Save logs as Zstandard (.zst)",
                    "When enabled, every log archive and automatic rotate "
                            + "uses Zstandard without running gzip. "
                            + "When disabled, the GZIP settings below are used. "
                            + "QuickTest restarts automatically when the native "
                            + "logger mode changes.",
                    CompressionEngine.Settings.read(ui.context).format
                            == CompressionEngine.Format.ZSTD);

            changed |= addListPreference(
                    ui,
                    preferenceFields,
                    CompressionEngine.PREF_RAPIDGZIP_THREADS,
                    "GZIP read worker threads",
                    threadEntries(),
                    threadValues(),
                    currentPreferenceString(
                            ui.context,
                            CompressionEngine.PREF_RAPIDGZIP_THREADS,
                            "auto"));

            changed |= addListPreference(
                    ui,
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
                    Integer.toString(
                            CompressionEngine.Settings.read(ui.context).gzipLevel));

            changed |= addListPreference(
                    ui,
                    preferenceFields,
                    CompressionEngine.PREF_GZIP_THREADS,
                    "GZIP worker threads",
                    threadEntries(),
                    threadValues(),
                    currentPreferenceString(
                            ui.context,
                            CompressionEngine.PREF_GZIP_THREADS,
                            "1"));

            changed |= addListPreference(
                    ui,
                    preferenceFields,
                    CompressionEngine.PREF_ZSTD_LEVEL,
                    "Zstandard compression level",
                    new String[] {
                            "1 - Fastest",
                            "3 - Default",
                            "6", "9", "12", "15", "19", "22 - Smallest"
                    },
                    new String[] {"1", "3", "6", "9", "12", "15", "19", "22"},
                    Integer.toString(
                            CompressionEngine.Settings.read(ui.context).zstdLevel));

            changed |= addListPreference(
                    ui,
                    preferenceFields,
                    CompressionEngine.PREF_ZSTD_THREADS,
                    "Zstandard worker threads",
                    threadEntries(),
                    threadValues(),
                    currentPreferenceString(
                            ui.context,
                            CompressionEngine.PREF_ZSTD_THREADS,
                            "1"));

            if (changed) {
                Object recycler = ui.recycler == null
                        ? null : ui.recycler.get(ui.fragment);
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
            PreferenceUi ui,
            PreferenceFields fields,
            String key,
            String title,
            String summary,
            boolean checked) throws Throwable {
        if (invokeMethod(ui.findPreference, ui.fragment, key) != null) {
            return false;
        }
        Class<?> preferenceClass = XposedHelpers.findClass(
                "androidx.preference.SwitchPreferenceCompat",
                ui.fragment.getClass().getClassLoader());
        Object preference = newPreference(
                preferenceClass, ui.context, fields, key, title, summary);
        setTwoStateChecked(preference, checked);
        attachPreference(preference, ui);
        return true;
    }

    private static boolean addListPreference(
            PreferenceUi ui,
            PreferenceFields fields,
            String key,
            String title,
            String[] entries,
            String[] values,
            String currentValue) throws Throwable {
        if (invokeMethod(ui.findPreference, ui.fragment, key) != null) {
            return false;
        }
        Class<?> preferenceClass = XposedHelpers.findClass(
                "androidx.preference.ListPreference",
                ui.fragment.getClass().getClassLoader());
        Object preference = newPreference(
                preferenceClass, ui.context, fields, key, title, null);
        configureListPreference(preference, entries, values, currentValue);
        attachPreference(preference, ui);
        return true;
    }

    private static PreferenceFields resolvePreferenceFields(
            PreferenceUi ui) throws Throwable {
        Class<?> preferenceClass = ui.preferenceClass;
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
        Object reference = invokeMethod(
                ui.findPreference, ui.fragment, knownKey);
        if (reference == null) {
            knownKey = null;
            for (Object child : ui.children) {
                if (!preferenceClass.isInstance(child)) {
                    continue;
                }
                for (Field field : stringFields) {
                    Object value = field.get(child);
                    if (!(value instanceof String)
                            || ((String) value).length() == 0) {
                        continue;
                    }
                    Object found = invokeMethod(
                            ui.findPreference, ui.fragment, value);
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
            Object preference, PreferenceUi ui) throws Throwable {
        invokeMethod(ui.attachManager, preference, ui.manager);
        ui.parent.set(preference, ui.screen);
        ui.children.add(preference);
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

            sourceFd = (ParcelFileDescriptor) invokeHandler(
                    handler,
                    getHandlerAccess(handler.getClass()).openFileDescriptor,
                    sourcePath,
                    "r");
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

            targetFd = (ParcelFileDescriptor) invokeHandler(
                    handler,
                    getHandlerAccess(handler.getClass()).openFileDescriptor,
                    temporaryPath,
                    "w");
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
            invokeHandler(
                    handler,
                    getHandlerAccess(handler.getClass()).renameTo,
                    temporaryPath,
                    finalPath);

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
            invokeHandler(
                    handler,
                    getHandlerAccess(handler.getClass()).renameTo,
                    sourcePath,
                    stagedPath);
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
        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Activity activity = foregroundActivity;
                        if (activity == null) {
                            return;
                        }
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

    private static HandlerAccess getHandlerAccess(Class<?> handlerClass)
            throws IOException {
        synchronized (RENAME_HOOK_LOCK) {
            HandlerAccess cached = handlerAccessByClass.get(handlerClass);
            if (cached != null) {
                return cached;
            }

            Method exists = findNamedInstanceMethod(
                    handlerClass, "exists", boolean.class, String.class);
            Method openFileDescriptor = findNamedInstanceMethod(
                    handlerClass,
                    "openFileDescriptor",
                    ParcelFileDescriptor.class,
                    String.class,
                    String.class);
            Method remove = findNamedInstanceMethod(
                    handlerClass, "remove", void.class, String.class);
            Method renameTo = findNamedInstanceMethod(
                    handlerClass,
                    "renameTo",
                    void.class,
                    String.class,
                    String.class);
            Method size = findNamedInstanceMethod(
                    handlerClass, "size", long.class, String.class);

            Field context = null;
            for (Class<?> cursor = handlerClass;
                    cursor != null && cursor != Object.class;
                    cursor = cursor.getSuperclass()) {
                for (Field field : cursor.getDeclaredFields()) {
                    if (!Modifier.isStatic(field.getModifiers())
                            && field.getType() == Context.class) {
                        if (context != null) {
                            throw new IOException(
                                    "multiple Context fields in handler hierarchy: "
                                            + context + ", " + field);
                        }
                        field.setAccessible(true);
                        context = field;
                    }
                }
            }
            if (context == null) {
                throw new IOException(
                        "Context field not found in " + handlerClass.getName());
            }

            HandlerAccess resolved = new HandlerAccess(
                    context,
                    exists,
                    openFileDescriptor,
                    remove,
                    renameTo,
                    size);
            handlerAccessByClass.put(handlerClass, resolved);
            return resolved;
        }
    }

    private static Method findNamedInstanceMethod(
            Class<?> start,
            String name,
            Class<?> returnType,
            Class<?>... parameterTypes) throws IOException {
        for (Class<?> cursor = start;
                cursor != null && cursor != Object.class;
                cursor = cursor.getSuperclass()) {
            for (Method method : cursor.getDeclaredMethods()) {
                if (!Modifier.isStatic(method.getModifiers())
                        && name.equals(method.getName())
                        && method.getReturnType() == returnType
                        && sameParameters(
                                method.getParameterTypes(), parameterTypes)) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        throw new IOException(
                "method not found: " + start.getName() + "." + name
                        + methodDescriptor(returnType, parameterTypes));
    }

    private static Object invokeHandler(
            Object handler, Method method, Object... arguments) throws Throwable {
        try {
            return method.invoke(handler, arguments);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            throw cause == null ? failure : cause;
        }
    }

    private static boolean existsWithoutCreating(Object handler, String path) {
        try {
            Object result = invokeHandler(
                    handler,
                    getHandlerAccess(handler.getClass()).exists,
                    path);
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
            Object result = invokeHandler(
                    handler,
                    getHandlerAccess(handler.getClass()).size,
                    path);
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
            invokeHandler(
                    handler,
                    getHandlerAccess(handler.getClass()).remove,
                    path);
        } catch (Throwable ignored) {
            // Missing stale or temporary document.
        }
    }

    private static Context getHandlerContext(Object handler) {
        if (handler == null) {
            return null;
        }
        try {
            Object context = getHandlerAccess(
                    handler.getClass()).context.get(handler);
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

    private static boolean hasGzipMagic(PushbackInputStream stream) throws IOException {
        byte[] header = new byte[2];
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
        } catch (IOException error) {
            readFailure = error;
        } finally {
            if (count > 0) {
                stream.unread(header, 0, count);
            }
        }
        if (readFailure != null) {
            throw readFailure;
        }
        return count == 2
                && (header[0] & 0xff) == 0x1f
                && (header[1] & 0xff) == 0x8b;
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

    private static boolean isGzipDocument(ContentResolver resolver, Uri uri) {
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
            // URI, MIME, and magic checks cover providers without metadata.
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                    // Provider-specific close failure.
                }
            }
        }

        if (hasGzipSuffix(name) || hasGzipSuffix(uri.getLastPathSegment())) {
            return true;
        }

        try {
            String mime = resolver.getType(uri);
            return "application/gzip".equalsIgnoreCase(mime)
                    || "application/x-gzip".equalsIgnoreCase(mime);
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

    private static boolean hasGzipSuffix(String value) {
        if (value == null) {
            return false;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.endsWith(".gz")
                || lower.matches(".*\\.gz\\.\\d+$")
                || lower.matches(".*\\.\\d+\\.gz$");
    }
}
