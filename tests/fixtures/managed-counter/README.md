# Managed counter proof of concept

`Counter.Next(int)` is a first-party C# method. This fixture uses the .NET 8 SDK compiler to generate real CIL; it is **not** a Windows Phone application or a runnable XAP. The LumiaX experiment executes the extracted instructions itself. The fixture tool reads the PE/CLI metadata as data and does not call `Counter.Next`.

From this directory, with the .NET 8 SDK installed:

```sh
dotnet build -c Release
dotnet bin/Release/net8.0/IlFixture.dll bin/Release/net8.0/IlFixture.dll counter.il
```

The optimized method body is `0217582A`. The JVM unit tests for `Int32Method` exercise those compiled bytes, error handling and 32-bit integer behavior. With the Android project's normal build prerequisites installed, run `./gradlew :runtimes:silverlight:test` from the project root.

For an end-to-end check of the isolated method, compile `CounterCheck.kt` and `Int32Method.kt` from `runtimes/silverlight/src/main/kotlin/org/lumiax/runtimes/silverlight/il/` together into one runnable JAR with Kotlin 2.1.20. Pass it the extracted body and a second body rebuilt from a copy of the fixture with `value + 4`. The check expects `0 -> 1 -> 2` from the first body and `41 -> 45` from the second with the same Kotlin interpreter.

## Direct managed assembly test

`FirstPartyInt32Assembly` can find `Counter.Next` by namespace, type and method name in a complete first-party DLL and pass its validated method body to the same interpreter. Compile `AssemblyCheck.kt`, `FirstPartyInt32Assembly.kt` and `Int32Method.kt` together with Kotlin 2.1.20, then pass the two compiled DLL paths directly to `AssemblyCheckKt`; no separate CIL extraction is needed. The check covers truncation, oversize input, missing method, wrong method signature, and unsupported `call` instructions. This path accepts only a small PE/CLI subset and is for the isolated test fixture, not arbitrary APK imports.

Reference: [ECMA-335, Partition III](https://ecma-international.org/publications-and-standards/standards/ecma-335/) for CIL; [Microsoft's Silverlight 8.1 retargeting notes](https://learn.microsoft.com/en-us/previous-versions/windows/apps/dn642081(v=vs.105)) for the Windows Phone SDK project and manifest requirements.

## What would count as launching a Windows Phone 8.1 app

1. Build an original Windows Phone Silverlight 8.1 sample using appropriate SDK/reference assemblies. Give its single page a button and a label; the click handler must use the guest `Counter.Next` result to update the label. Do not use proprietary apps, Store encryption, or DRM as prerequisites.
2. Expand managed assembly loading beyond the fixture subset, add a managed execution path that can call guest methods, and a narrowly scoped host for the sample's public page, button, event and text APIs. Keep host and guest capabilities separate. The counter experiment cannot handle UI calls, exception handlers, or arbitrary packages and is not wired to the installer or UI.
3. On an Android device, import the SDK-built fixture, open its guest page, then tap and observe the guest result change from 0 to 1 to 2. Build a second fixture with a different increment and verify the result changes accordingly, without changing the Android host. Parsing the manifest, reporting compatibility, or updating a counter entirely in Android does not pass.

This experiment does not change `SilverlightRuntime` availability. It does not use the native execution probe, generated machine code, sandbox bypasses, or signing/DRM workarounds.
