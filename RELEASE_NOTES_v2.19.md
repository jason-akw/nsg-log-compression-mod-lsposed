# NSG Log Compression Mod v2.19

First public source release.

## Highlights

- Transparent `.zst` log reading.
- Zstandard-only output when the Zstandard option is enabled.
- Native automatic GZIP suppression for QuickTest 4.8.8 ARM64.
- Configurable GZIP and Zstandard levels and worker counts.
- Parallel compression for manual save, automatic NSG rotation, and trace
  rotation.
- Persistent in-app progress from the beginning of every compression path.
- Manual save now stages the source immediately and compresses it on a
  background worker, so progress is visible while work is active.
- English-only module interface.
- Android R+ compatible APK resource alignment.

## Tested target

- QuickTest 4.8.8 (`com.qtrun.QuickTest`)
- Pixel 7
- ARM64

## APK checksum

`QuickTest-Log-Compression-LSPosed-v2.19.apk`

SHA-256:
`0631F60782E9D8DEE07EAE1D51EFA96E4DF7D63507D4FA1954008E4E8796510C`
