# 0.6.5-dev fix8: Opera Mini compatibility fixes

Observed (Opera Mini, Compatibility Lab + host page): 25/32 native WinRT activations failed, `App` constructor NRE,
`Monitor.Wait idle yield` dispatcher error, 4 unsupported XAML elements, 165 "unsupported" ARM ops.

- **NativeProcess**: `finished` is process-wide and stays `true` after DllMain. Import thunks run on re-entrant
  activation CPUs then skipped the return-to-LR, falling through into neighbouring thunks (bogus PCs such as
  `0xfffffffe`). Only a transition caused by the handler itself now suppresses the return.
- **NativeProcess**: CRT data imports (`_environ`, `__argc`, `_fmode`, ...) resolve to writable guest data instead of
  executable thunks (fixes write faults inside the thunk region at `0xfe0001c8`).
- **NativeProcess**: guest fault messages now carry pc/lr/sp/r0-r3, last SVC and, when applicable, the import thunk label.
- **Silverlight**: `Application.Current` is the App instance while its constructor runs.
- **Silverlight**: `Monitor.Wait` on a guest worker thread parks it until `Pulse`/`PulseAll` instead of throwing.
- **XAML**: templated custom controls resolve their visual tree from `Themes/Generic.xaml`.
- **BCL**: `BackgroundWorker`, `Enumerable.GroupBy`/`IGrouping.Key`, `VisualStateManager.GoToState`, `MethodBase.GetParameters`, `ContractHelper.RaiseContractFailedEvent`, `PhoneApplicationService.ContractActivated`.
- **NativeProcess**: unwound `NotImplementedException` from `ActivateInstance` returns E_NOTIMPL.
- **ArmInstructionScanner**: `0xDEADBEEF` literal words are no longer counted as BKPT/UDF.
