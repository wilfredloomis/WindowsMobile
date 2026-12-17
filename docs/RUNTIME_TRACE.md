# Runtime trace

Under **Compatibility Lab** in the Android inspector, a bounded trace is appended to the local report for an eligible Silverlight probe. The result describes what that probe observed. Normal Silverlight sessions do not capture trace unless the caller supplies a `RuntimeTrace` to `SilverlightRuntime.launch` or `SilverlightAppSession.launch`. The native interpreter fixture API accepts an optional recorder; this does not switch on a native package runtime.

## What is recorded

| Area | Actual hook |
|---|---|
| Assembly | Silverlight managed load success, failed declared/managed load, or skip code for non-managed PE, satellite resource or unclassified images. No filenames or binding keys. |
| CIL | Entry to a managed method with a body. Optional per-instruction markers, and fixed-code gaps for unsupported calls and instructions. No opcode, operand, symbol or guest register contents. |
| Reflection | A reflection bridge call returned a handled result. The trace does not say that a requested type or member was found. |
| XAML | Page parser result and installation of a page tree into the Silverlight session. Does not prove Android drew a frame. |
| Network | Request, gate denial, explicit cancellation, final response outcome and dispatcher callback outcome where applicable. Does not include the address, HTTP headers, method, body, status code, or user state. |
| Exception | CIL frame dispatch: a handler/filter/finally route was entered, or the exception was propagated. This is not a full unwind record. |
| Lifecycle | Silverlight startup, suspension, resumption and closing. |
| Native fixture interpreter | PE image load result, import-thunk entry, start/finish/fault of `NativeProcess.run`; surfaced guest memory faults. |
| Guest memory and synchronization | Native-process heap and virtual alloc/free outcomes, event signal and wait result. Not a read/write trace. |

Only sequence, enum stage, enum outcome and enum reason are stored. The trace accepts no guest strings, paths, identifiers, secrets, timestamps, exception messages, or guest memory bytes. A small part of the same event budget protects the first actionable failures by stage: assembly, lifecycle startup, page XAML parse/tree and compatibility gaps. Capacity is still 80 in Compatibility Lab and 512 by default (1 to 4,096 supported); small capacities may preserve fewer distinct stages. Optional skips do not use protected slots. Routine events roll off, and the report counts all dropped events. The first-gap section is evidence of a gap, not proof that it stopped startup. No upload or background persistence is built in.

## Export and playback

`RuntimeTrace.snapshot().export()` returns a local, versioned text document beginning `LUMIAX_TRACE_V2 <dropped>`, followed by `<sequence> <stage> <outcome> <reason>` lines. Retained sequences can have gaps. Playback also accepts the legacy contiguous V1 format. `RuntimeTrace.playback(reader)` parses and validates a bounded number of records for inspection. It never executes guest code, performs networking, simulates an event, or replays an app. The current Android report shows the text inline; there is no dedicated file picker/export screen or deterministic scenario runner.
