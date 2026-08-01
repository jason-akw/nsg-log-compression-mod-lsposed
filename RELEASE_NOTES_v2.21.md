# 2.21 — rapidgzip log reader

- Replaces QuickTest's `.gz` log-viewing input stream with rapidgzip 0.16.0.
- Uses native ARM64 parallel decompression with a 4 MiB chunk size and CRC32
  verification before QuickTest copies data into its native viewer.
- Detects GZIP by document name, MIME type, or magic bytes, including rotated
  names such as `.gz.N` and `.N.gz`.
- Adds `GZIP read worker threads` under `Settings > Experiment`, with
  Auto/1/2/4/8 choices and Auto as the default.
- Keeps the original Java GZIP reader as a setup-time compatibility fallback
  for providers that do not expose a usable random-access file descriptor.
- Adds ARM64 JNI packaging/symbol verification and Android instrumentation
  coverage for single-member, concatenated-member, and truncated GZIP files.

The GZIP and Zstandard write/compression paths are unchanged in this release.
