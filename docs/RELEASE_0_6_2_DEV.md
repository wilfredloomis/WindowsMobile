# 0.6.2-dev: Managed enum parsing and diagnostics (archived)

Based on LumiaX 0.6.1-dev source, SHA-256 `61161394f64ebcc65a663538e40439fc311d7490f9b011f1415af807a6e7aeb0`.

- `System.Enum.Parse(Type, String)` and `Parse(Type, String, Boolean)` now support enums declared in loaded guest assemblies with any of the eight signed or unsigned integral backing types. The interpreter preserves 32-bit and 64-bit stack representations, checks numeric bounds, and keeps type identity when boxing and unboxing guest enum values. CLR framework enums not present in the loaded metadata, unresolved or ambiguous type bindings, and other overloads are not assumed to work.
- Compatibility Lab separates the observed `Enum.Parse` overload and fixed reason from the combined missing-items list. This diagnosis can come from startup or the probe's optional button interaction. It reveals neither argument text nor the guest type name. The fixed-format runtime trace is unchanged. The earlier screenshots do not tell us which remaining failure branch applied on the device.
- LINQ-to-SQL creation and schema APIs remain unsupported: the loader does not expose the mapping attributes needed to discover tables and columns, and there is no mapped relational provider or tested, atomic migration path. No empty database markers, no simulated migrations, and no changes to package gates, native execution, camera access or licensing.

## Verification

Gradle ran 172 JVM cases across core, emulator, runtime and shell modules: 171 passed, one skipped, no failures. Fixtures exercise CIL calls, numeric bounds, named constants, unboxing and diagnostic privacy. No third-party Windows Phone app was run, and neither AllTube Player Pro nor Lumia Camera is confirmed to launch.

The Android `:app:assembleDebug` task passed, including the ARM64 JNI build. The debug APK (`org.lumiax`, version code 8) passed signature v2, alignment, and archive checks. Android Gradle packaged two unstripped libraries with a debug-build warning. The APK certificate differs from 0.6.1-dev, so the new APK cannot update that installation in place. Do not remove the working install to try it if you need its data. No Android device install or instrumentation test was run.

See [0.6.1-dev release notes](RELEASE_0_6_1_DEV.md) for prior changes and [runtime trace](RUNTIME_TRACE.md) for its privacy boundaries.
