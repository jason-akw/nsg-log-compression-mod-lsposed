# Android-compatible Aircompressor fallback

The module's primary Zstandard implementation is zstd-jni. Aircompressor 0.27
is kept as a pure-Java fallback for cases where the native library cannot be
loaded.

Android does not expose the five-argument
`sun.misc.Unsafe.copyMemory(Object, long, Object, long, long)` method to normal
application bytecode. The fallback used by this project replaces those calls
with `UnsafeUtil.copyMemory(...)`, which validates byte-array operands and uses
`System.arraycopy`.

The checked-in JAR was produced from Aircompressor 0.27 as follows:

1. Extract the upstream JAR into a temporary directory.
2. Keep `io.airlift.compress` common interfaces and
   `io.airlift.compress.zstd`.
3. Compile this directory's `UnsafeUtil.java` for Java 8 and replace the
   upstream class.
4. Run `tools/patch_aircompressor.py` over the extracted Zstandard class files
   to redirect hidden `Unsafe` fields and method calls.
5. Repack the resulting classes as
   `app/libs/aircompressor-zstd-android-lite-0.27.jar`.

Aircompressor remains licensed under the Apache License 2.0.
