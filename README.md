# NSG Log Compression Mod (LSPosed)

An LSPosed module for QuickTest (`com.qtrun.QuickTest`) that adds fast,
parallel rapidgzip reading, transparent Zstandard reading, and configurable
GZIP/Zstandard archive creation.

The module-provided interface is English-only. All controls are added under
`Settings > Experiment`, and Zstandard output is disabled by default.

## Features

- Opens `.gz` logs through the native rapidgzip 0.16.0 parallel decoder.
- Opens `.zst` logs transparently from QuickTest.
- Detects standard and rotated GZIP names by metadata and magic bytes.
- Verifies GZIP CRC32 and supports concatenated multi-member archives.
- Saves manual log archives as `.zst` when Zstandard mode is enabled.
- Converts automatic NSG and trace rotations with the selected format.
- Suppresses QuickTest's native GZIP compressor while Zstandard mode is active,
  so a rotation produces Zstandard output instead of an intermediate `.gz`.
- Locates the native `ArchiveCompressor::run` vtable slot dynamically through
  C++ RTTI instead of embedding a QuickTest-version-specific address.
- Supports parallel 4 MiB Zstandard frames and concatenated GZIP members.
- Shows live progress for automatic NSG rotation, trace rotation, and manual
  save/archive operations in both formats.
- Runs manual archive compression on a background worker after atomically
  staging the current raw log, allowing progress to render before compression
  completes.
- Declares QuickTest (`com.qtrun.QuickTest`) as the recommended LSPosed scope.
- Keeps existing `.gz` names unchanged while viewing logs; `.zst` presentation
  rewriting is limited to the active Zstandard save operation.
- Marks the already-decoded rapidgzip socket as a plain log for QuickTest's
  native reader, preventing a second GZIP decode while retaining the visible
  `.gz` filename.

## Settings

The following controls are injected into `Settings > Experiment`:

| Setting | Values | Default |
| --- | --- | --- |
| Save logs as Zstandard | Off / On | Off |
| GZIP read worker threads | 1, 2, 4, 8, Auto | Auto |
| GZIP compression level | 1-9 | 6 |
| GZIP worker threads | 1, 2, 4, 8, Auto | 1 |
| Zstandard compression level | 1, 3, 6, 9, 12, 15, 19, 22 | 3 |
| Zstandard worker threads | 1, 2, 4, 8, Auto | 1 |

Compression `Auto` uses the available CPU count, capped at eight workers.
GZIP read `Auto` delegates core selection to rapidgzip.

Changing the format restarts QuickTest so the native logger guard can be
installed before the next rotation.

## Compatibility

- Dynamically verified QuickTest releases: 4.7.14, 4.8.1, 4.8.3, 4.8.4,
  4.8.6, 4.8.7, and 4.8.8
- The 4.8.8 verification includes the Google Play package (`versionCode`
  `4080830`) and the provided qtrun release APK.
- Package: `com.qtrun.QuickTest`
- Android 6.0 or newer
- ARM64 devices
- LSPosed API 93 or newer

The native guard searches the loaded ARM64 ELF image for the unique
`Arch::ArchiveCompressor` RTTI/typeinfo/vtable chain, verifies every pointer,
and patches only the resolved `run()` slot. If a future build removes that RTTI
or produces an ambiguous match, the guard reports an error and leaves the
target untouched.

To verify another APK offline:

```text
python tools/verify_dynamic_guard.py QuickTest-release.apk
python tools/verify_java_contracts.py QuickTest-release.apk
```

Built module APKs can also be checked for the Android R+
`resources.arsc` packaging rule, Xposed entry point and recommended scope,
ARM64 native payloads, 16 KiB ELF page alignment, and the exported
dynamic-guard JNI entry point:

```text
python tools/verify_module_apk.py app-debug.apk
```

## Install

1. Download the signed APK from the
   [latest release](../../releases/latest).
2. Install the APK.
3. Enable `QuickTest Log Zstd` in LSPosed.
4. Confirm the preselected QuickTest scope (`com.qtrun.QuickTest`).
5. Restart QuickTest, then open `Settings > Experiment`.

## Build

Requirements:

- JDK 17
- Android SDK 35
- Android NDK `27.2.12479018`
- CMake `3.22.1`
- Gradle 8.9

Build a debug APK:

```text
gradle --no-daemon :app:assembleDebug
```

Build an unsigned release APK:

```text
gradle --no-daemon :app:assembleRelease
```

The build extracts the ARM64 `libzstd-jni-1.5.7-11.so` from its pinned Maven
dependency and builds `libqtguard.so` plus `librapidgzip_jni.so` with the NDK.
Release signing credentials are intentionally not stored in this repository.

rapidgzip 0.16.0 is vendored as a minimized, provenance-pinned header source
set under [`third_party/rapidgzip`](third_party/rapidgzip). The Android target
uses platform `libz`; upstream tools, Python bindings, benchmark results,
ISA-L, rpmalloc, and bundled zlib copies are excluded.

The checked-in Aircompressor JAR is a Zstandard-only Android compatibility
fallback. Its patch source and rebuild notes are under
[`third_party/aircompressor`](third_party/aircompressor).

## Verification

The dynamic native locator passed simulated Android loading and
relocation against all seven qtrun versions listed above, plus the Google Play
4.8.8 package. The Experiment fragment, inflater, manager/screen/children
graph, handler owner, handler Context, and Preference attach/setter members are
resolved by runtime structure and method signature. No AndroidX obfuscated
field or method name is embedded in those paths. The DEX contract verifier
also passed every listed APK and detects incompatible future layouts before
installation.

The compression paths were tested on a Pixel 7 with QuickTest 4.8.8:

- Zstandard level 22 with 8 workers processed 63.1 MiB and 195.4 MiB rotations
  with all eight workers active; both outputs passed `zstd -t`.
- GZIP level 6 with Auto/8 workers processed a 161.2 MiB rotation as 41
  concatenated members.
- A 129.2 MiB manual Zstandard save displayed progress from 0% through 100%,
  preserved the complete input, and produced a valid 12.0 MiB archive.
- The signed v2.19 release uses APK Signature Scheme v1, v2, and v3.
- `resources.arsc` is uncompressed and four-byte aligned for Android R+.

The rapidgzip read path was tested separately on an ARM64 Android 16 device:

- rapidgzip decoded 52.1 MB single-member and concatenated-member fixtures to
  identical SHA-256 output; a truncated fixture raised an EOF error.
- On the same device, decoding a 520.6 MB log to `/dev/null` took 1.13 s with
  one worker and 0.65 s with eight workers; the eight-worker run peaked at ten
  process threads including the test main/monitor threads.
- The exact 632.8 MB Pixel 7 test log decoded to 1,903,495,044 bytes with an
  identical SHA-256 digest using one and eight workers. The native harness took
  15.3 s with one worker and 6.4 s with eight workers.
- The full QuickTest 4.8.8 viewer flow reached `Replaying (Available)` with the
  same file while Zstandard output was enabled. The UI retained the original
  `.gz` name and the module log confirmed eight rapidgzip workers.

Useful LSPosed verification messages include:

```text
native automatic gzip dynamically disabled at ArchiveCompressor::run
parallel zstd finished; requestedWorkers=...; peakWorkers=...
parallel gzip finished; requestedWorkers=...; peakWorkers=...
rapidgzip 0.16.0 decoding ...; workers=...
automatic rotate committed through NSG document handler
```

## Repository scope

This repository contains the LSPosed module implementation and its build files.
It does not contain the QuickTest APK, decompiled QuickTest sources, device
logs, signing keys, or test-device data.

## License

The module code is released under the MIT License. Bundled and downloaded
third-party components retain their own licenses; see
[`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).
