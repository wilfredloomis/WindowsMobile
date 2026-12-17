# 0.6.5-dev: failed-page state and generic method-lookup diagnostics

This update applies the Lab 2 / Lab 2.1 failure-reporting work to the current
0.6.5-dev main line, without adopting the Lab resolver and without changing which
guest calls resolve.

## Changes

- **Failed page construction is now a distinct, visible state.**
  `SilverlightAppSession` treats a guest page constructor exception as a hard
  page failure: it records a structured `RUNTIME_ERROR` diagnostic with symbol
  `Page constructor`, fails the `XAML_TREE` trace stage, and no longer falls back
  to presenting the un-initialized XAML markup as a running page. The snapshot
  carries `pageConstructionFailed`, and the host screen shows
  `Page failed to load` in the state line, in a banner when a previous page is
  still behind the failure, and on the empty surface instead of the generic
  "No visual content loaded". Arc shape rendering and all other 0.6.5-dev host
  behavior are unchanged.

- **Unresolved calls on closed generic types now say where the lookup stopped.**
  The CLI loader records TypeSpec generic-owner metadata (defining type and
  assembly) and method generic arity from ECMA-335 signatures. When a call whose
  MemberRef is parented to a constructed generic type still cannot be dispatched
  by the existing resolver or the BCL host, the `MISSING_METHOD` diagnostic
  detail names the exact stage with fixed labels plus metadata names, for example
  `Generic static call on UCComUI.toolkit.MUILayerService\`1: no exact signature
  match among 3 same-name candidate(s)` or `...: assembly 'X' is not loaded`,
  instead of a bare "Unimplemented framework or guest method call". The generic
  launch-handler gap reported in the field is now distinguishable from a missing
  assembly or a missing type definition.

## Deliberately unchanged

- Method resolution semantics: the existing resolver dispatches exactly the same
  calls as before. The new code runs only after resolution has already failed and
  only shapes the diagnostic text. The Lab 2 exact metadata-backed generic
  resolver, its constructed-generic `newobj` allocation, and the staged
  `ResolveGenericTypeSpecMember` path are not part of this update.
- The Lab 2 defensive `FieldRVA` / `InitializeArray` bounds, managed-task
  continuation caps, and the Lab application identity (separate `org.lumiax.lab2`
  package) are not part of this update. This remains the main-line
  `org.lumiax` / `0.6.5-dev` (versionCode 11) source; building it produces the
  main application, not a separate install.
- Array-typed signatures still compare as unsupported in the new matcher, matching
  the documented Lab 2.1 limit (rank-1 and multidimensional arrays render
  identically in the metadata reader).

## Verification

- `./gradlew :runtimes:silverlight:test`: 74 JVM tests, 0 failures. New coverage:
  `GenericTypeSpecDiagnosticsTest` (3 tests: a still-resolving closed-generic call
  executes with no diagnostics; a missing member reports the signature-match
  stage; an unloaded owner assembly reports the missing-assembly stage),
  `SilverlightRuntimeEndToEndTest.failed initial page construction does not
  present fallback markup as running`, and an `EnumTypeResolutionTest` regression
  that a closed-generic static member ref still resolves to its definition.
- `./gradlew :app:testDebugUnitTest`: app module including the Compose host
  screen compiles; 5 unit tests pass.
- Full `./gradlew test` across all modules: see release packaging note (results
  recorded at delivery time).
- Source and UI wiring are verified by these JVM tests; Android on-device visual
  rendering of the new failure surface has not been run. No third-party guest
  packages were executed, and no APK was built for this update.
