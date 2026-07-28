# The current release does not enable shrinking. Keep these rules for builds
# that opt into R8 later.
-keep class com.codex.quicktestzstd.** { *; }
-keep class de.robv.android.xposed.** { *; }
-keep class com.github.luben.zstd.** { *; }
-keep class io.airlift.compress.zstd.** { *; }
