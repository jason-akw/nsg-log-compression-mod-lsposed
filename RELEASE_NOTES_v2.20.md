# NSG Log Compression Mod v2.20

## Dynamic cross-version native guard

- Removed the QuickTest 4.8.8-specific `ArchiveCompressor::run` address,
  vtable slot, and return-stub offsets.
- Locates `Arch::ArchiveCompressor` at runtime through its Itanium C++ ABI
  RTTI name, typeinfo object, and vtable relationship.
- Resolves the third virtual function slot (`run`) and finds a safe ARM64
  return instruction inside the resolved function.
- Uses `dl_iterate_phdr` instead of calculating a library base from
  `/proc/self/maps`.
- Validates that the RTTI, typeinfo, and vtable matches are unique and that
  all virtual function pointers are inside the target executable segment.
- Leaves the target untouched when any validation is ambiguous or fails.
- Preserves the actual memory-page permissions and supports both 4 KiB and
  16 KiB page-size devices.

## Cross-version Java hooks

- Resolves the Experiment preference inflater by method signature and resource
  name instead of assuming the Experiment fragment is `t7.t`.
- Resolves the active log-handler subclass from the object supplied to
  `TestService.setLogFileHandler`, replacing the fixed `t7.g0$a` class name.
- Resolves the log-handler owner methods and Context field from the live
  handler object; the obfuscated `com.qtrun.sys.f` class and `b` field are no
  longer embedded.
- Resolves the AndroidX fragment class, manager/screen/children graph,
  find/attach methods, parent field, Switch setter, List fields/setters, and
  Preference key/title/summary fields structurally. Google Play 4.8.8 shifts
  several of these obfuscated members even though their behavior is unchanged.

## Offline verification

The dynamic locator passed simulated Android relocation/loading for these
provided ARM64 QuickTest releases:

- 4.7.14
- 4.8.1
- 4.8.3
- 4.8.4
- 4.8.6
- 4.8.7
- 4.8.8 (Google Play `versionCode 4080830` and qtrun release)

Both 4.8.8 APKs expose the same ARM64 `libqtrun_arch_jni.so` SHA-256:
`b2e817948e3bf933a6620ab135c149293acb5110d589682ec1a087b5fdb3d79d`.

Run the verifier against another APK before installation:

```text
python tools/verify_dynamic_guard.py QuickTest-release.apk
python tools/verify_java_contracts.py QuickTest-release.apk
```
