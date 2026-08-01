# 2.22 GZIP display-name and LSPosed scope fix

- Stops the global save-toast hook from rewriting unrelated `.log.gz` names
  while a user is viewing an existing GZIP log.
- Limits `.gz` to `.zst` presentation changes to the output path belonging to
  the active Zstandard save session.
- Declares `com.qtrun.QuickTest` as the module's recommended LSPosed scope via
  the legacy `xposedscope` manifest metadata and a packaged string array.
- Adds JVM regression tests for unrelated GZIP names, active Zstandard output,
  basename-only toast paths, and GZIP-mode output.
- Prevents QuickTest's native viewer from applying GZIP decompression a second
  time after rapidgzip has already decoded the ContentResolver stream. Only the
  internal native-reader URI is made codec-neutral; the visible `.gz` filename
  remains unchanged.
- Extends APK verification and CI to check the scope declaration and unit tests.
- Validated the full QuickTest 4.8.8 viewer flow on a Pixel 7 with a 632.8 MB
  GZIP log: rapidgzip used eight workers, QuickTest reached `Replaying
  (Available)`, and the visible name stayed `.gz` while Zstandard output was
  enabled.
