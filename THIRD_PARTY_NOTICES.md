# Third-party notices

## rapidgzip 0.16.0

The native parallel GZIP reader includes selected source trees from
[mxmlnkn/rapidgzip](https://github.com/mxmlnkn/rapidgzip), tag
`rapidgzip-v0.16.0`, and its pinned librapidarchive source.

rapidgzip and librapidarchive are dual-licensed under the Apache License 2.0
or the MIT License. Copyright (c) 2019-2023 Maximilian Knespel. Both upstream
license texts and exact source provenance are included under
`third_party/rapidgzip`.

## Aircompressor 0.27

The Android-compatible Zstandard fallback in
`app/libs/aircompressor-zstd-android-lite-0.27.jar` is derived from
[Airlift Aircompressor](https://github.com/airlift/aircompressor), version
0.27, which is licensed under the Apache License 2.0.

The JAR contains only the common compression interfaces and Zstandard package.
Its Android compatibility changes are documented and provided as source under
`third_party/aircompressor` and `tools/patch_aircompressor.py`.

The Apache License 2.0 text is included at
`third_party/aircompressor/LICENSE`.

## zstd-jni 1.5.7-11

[zstd-jni](https://github.com/luben/zstd-jni), version 1.5.7-11, is resolved
from Maven during the build. It is distributed under the BSD 2-Clause License.
Its upstream license and notices apply to the downloaded Java classes and
native library.

## Xposed API

The Xposed API is a compile-only dependency. No Xposed framework classes are
packaged into the module APK.
