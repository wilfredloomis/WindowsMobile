# 0.6-dev: Runtime Integrity & Unified Guest OS

This is a development update based on `LumiaX-v0.5.7-complete-b57ba247.zip` (SHA-256 `eeb016c856e28fc035f40c89ed130586b21981fee50f71b85806ea1bab29bb24`). The upload diverged from the earlier v2 stability/compatibility ZIP. This update restores the WebClient transport, per-client event/cancellation behavior and dispatcher ownership from that line. It does not merge the earlier exact overload, assembly-scoped static-field, typed fault and guest reflection changes wholesale. The current branch has its own CLR and exception fixtures; passing them is not evidence that the omitted v2 cases are retained.

## Changes

- The Compatibility Lab displays observed status independently of eligibility. A runtime crash or failed test makes the result fail. The default probe reports networking as skipped, and only reports CIL execution if the interpreter actually stepped an instruction.
- Runtime tracing records real, bounded events. Compatibility Lab shows a local trace. Programmatic export and playback work on records only, not on executable guest scenarios. See [Runtime trace](RUNTIME_TRACE.md).
- A shared wait coordinator consumes auto-reset events only after a complete wait-all or lowest-index wait-any selection. It uses a single timeout, wakes on signals and handle closure, and handles interruption. Default infinite waits are bounded by policy: an unsignaled infinite wait returns timeout unless blocking has been explicitly enabled for a fixture. This is not full Windows threading or APC semantics.
- Heap APIs validate handles, allocation ownership and block starts. Checked sizes reject overflowing allocations. Failed growth keeps the old block, and zero-initializing growth clears newly exposed bytes. `calloc` checks unsigned size multiplication before allocating.
- Guest VM reserve, commit, decommit, release and protect operate in a bounded simulated arena. The supported protection subset is no-access, read-only and read/write. Executable dynamic pages, host memory mapping, and full Windows allocation flags are intentionally not supported. Native runtime diagnostics use the shared virtual OS collector, not new host access.
- Fixed compile errors in Thumb instruction fetch, BCL HTML quote conversion and CIL local function order; replaced references to a missing test VFS with temporary folders. Pinned the NDK and restored the Gradle distribution checksum. Shell notification fixtures now reach virtual service dispatch rather than generic UI fallback.

## Verified

- `:app:assembleDebug` succeeded with JDK 17.0.21.1, Gradle 8.11.1, Kotlin 2.1.20, Android Platform/Build Tools 35, NDK 27.2.12479018 and CMake 3.22.1. Gradle compiled and packaged the ARM64 JNI library. It reported that two native libraries could not be stripped and packaged them unstripped.
- APK: `org.lumiax`, version `0.6-dev` (code 6), minimum Android 10 (API 29), target 35. Android Build Tools verified APK Signature Scheme v2, alignment and ZIP integrity. SHA-256: `50c070d3beabfacc34087d50bfe6f8ff25c0403113677098f92992f48c283e46`.
- The earlier `0.2-radio-input-debug` APK uses a different signing certificate for the same package name. Android cannot update that installation in place with this debug APK. Do not remove an existing installation to try it without a plan to preserve its data.
- 158 JUnit tests passed on JDK 17.0.21.1 against compiled core, emulator, runtime and shell modules. Tests included first-party managed/ARM interpreter fixtures, wait-all and handle closure, allocation ownership and limits, virtual page semantics, recorder overflow/export/playback, real probe events, and cancellation on a stalled local HTTP call. This count excludes Android app unit tests, C++ host tests and instrumentation.

## Still open

No APK was installed or executed during verification. No genuine Windows Phone app, Android UI/rendering path, native package, WinRT app or XNA game was launched. Full CLR binding/typed unwinding and exact reflection, complete Windows guest memory and threading rules, native DLL/virtual OS service routing, WinRT projection, wider BCL/device services and deterministic guest replay are still separate work. The next app-facing milestone is an authorized real Silverlight 8.1 test on Android covering UI, navigation, networking, storage and lifecycle.
