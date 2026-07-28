# NSG Log Compression Mod (LSPosed)

An LSPosed module for QuickTest 4.8.8 (`com.qtrun.QuickTest`) that adds
transparent Zstandard log reading and configurable GZIP/Zstandard archive
creation.

The module-provided interface is English-only. All controls are added under
`Settings > Experiment`, and Zstandard output is disabled by default.

## Features

- Opens `.zst` logs transparently from QuickTest.
- Saves manual log archives as `.zst` when Zstandard mode is enabled.
- Converts automatic NSG and trace rotations with the selected format.
- Suppresses QuickTest's native GZIP compressor while Zstandard mode is active,
  so a rotation produces Zstandard output instead of an intermediate `.gz`.
- Supports parallel 4 MiB Zstandard frames and concatenated GZIP members.
- Shows live progress for automatic NSG rotation, trace rotation, and manual
  save/archive operations in both formats.
- Runs manual archive compression on a background worker after atomically
  staging the current raw log, allowing progress to render before compression
  completes.

## Settings

The following controls are injected into `Settings > Experiment`:

| Setting | Values | Default |
| --- | --- | --- |
| Save logs as Zstandard | Off / On | Off |
| GZIP compression level | 1-9 | 6 |
| GZIP worker threads | 1, 2, 4, 8, Auto | 1 |
| Zstandard compression level | 1, 3, 6, 9, 12, 15, 19, 22 | 3 |
| Zstandard worker threads | 1, 2, 4, 8, Auto | 1 |

`Auto` uses the available CPU count, capped at eight workers.

Changing the format restarts QuickTest so the native logger guard can be
installed before the next rotation.

## Compatibility

- QuickTest 4.8.8
- Package: `com.qtrun.QuickTest`
- Android 6.0 or newer
- ARM64 devices
- LSPosed API 93 or newer

The native rotation guard contains QuickTest 4.8.8 ARM64-specific offsets.
Other QuickTest versions require new offsets and verification.

## Install

1. Download the signed APK from the
   [latest release](../../releases/latest).
2. Install the APK.
3. Enable `QuickTest Log Zstd` in LSPosed.
4. Scope the module to QuickTest (`com.qtrun.QuickTest`).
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
dependency and builds `libqtguard.so` with the NDK. Release signing credentials
are intentionally not stored in this repository.

The checked-in Aircompressor JAR is a Zstandard-only Android compatibility
fallback. Its patch source and rebuild notes are under
[`third_party/aircompressor`](third_party/aircompressor).

## Verification

Version 2.19 was tested on a Pixel 7 with QuickTest 4.8.8:

- Zstandard level 22 with 8 workers processed 63.1 MiB and 195.4 MiB rotations
  with all eight workers active; both outputs passed `zstd -t`.
- GZIP level 6 with Auto/8 workers processed a 161.2 MiB rotation as 41
  concatenated members.
- A 129.2 MiB manual Zstandard save displayed progress from 0% through 100%,
  preserved the complete input, and produced a valid 12.0 MiB archive.
- The signed v2.19 release uses APK Signature Scheme v1, v2, and v3.
- `resources.arsc` is uncompressed and four-byte aligned for Android R+.

Signed v2.19 APK SHA-256:

```text
0631F60782E9D8DEE07EAE1D51EFA96E4DF7D63507D4FA1954008E4E8796510C
```

Useful LSPosed verification messages include:

```text
native automatic gzip disabled at ArchiveCompressor::run
parallel zstd finished; requestedWorkers=...; peakWorkers=...
parallel gzip finished; requestedWorkers=...; peakWorkers=...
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
