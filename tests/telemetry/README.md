# Candidate-only telemetry verification

This suite is intentionally independent of the frozen v1.0.0 tests. It refuses the installed target unless `versionName` exactly equals `1.0.1` (or an explicitly supplied expected version). Do not install the candidate into an emulator while the frozen suite is active. Never use a personal device.

1. Compare `compare_payload.py FROZEN.apk CANDIDATE.apk` separately for both ABI builds. Same ABI library and all graph/weight SHA-256 values are necessary before carrying over the frozen native outputs. This does not audit the Java/DEX logic, signature or permissions; verify permissions, your certificate and 16 KiB alignment separately using the build tools.
2. Build the same-signature test-only APK with `bash tests/telemetry/build-qa.sh`. Do not distribute its APK or signing secrets.
3. Run the dedicated launcher with `bash tests/telemetry/start-local.sh <candidate x86_64 APK>`. Its AVD files are in a fresh absolute `/tmp/esr-v101-telemetry-avd-*` directory, logs under `state/v101-emu`, ADB server 5051 and serial emulator-5582. The baseline server 5049 / emulator-5580 is never used. The launcher normally waits for baseline completion; only the project coordinator may opt in to parallel test VMs with `ESR_TELEMETRY_ALLOW_INDEPENDENT=1` after baseline core/UI pass. Its runner refuses other serials and checks x86_64, QEMU, unchanged native/models, candidate version and absent permissions before installation.
4. The test injects one 129×97 synthetic image selection (no file picker/grant test), then clicks the actual anime/2×/forced CPU/start/stop controls in the app view hierarchy. It checks the initial measuring state, two different elapsed values with 0–100% app CPU samples, explicit CPU backend and CPU denominator, a real tile total, and absence of telemetry after cancellation. It deliberately cancels before full inference; native quality and exports stay covered by the frozen suite when payload identity is established.
5. Optional screenshot `telemetry-active.png` is saved in this app's external files under `esr-telemetry-qa-only`. Rotate or background/return manually on the disposable emulator if needed: timer should keep elapsed since batch start, stop foreground sampling while paused, and resample CPU after return. This suite does **not** prove GPU counters, ARM execution or performance. On a true Vulkan GPU, test the backend label and its honest “GPU 利用率不可读取” fallback; never infer GPU percentage from backends or CPU time.

## Slow-emulator photo fallback

If the frozen full-size photo suite exceeds the software-emulator timeout, the candidate launcher can run a distinct single-tile photo check instead:

```bash
ESR_V101_QA_MODE=photo-tiny bash tests/telemetry/start-local.sh /path/to/candidate-x86_64.apk
```

This reuses the candidate-only port/serial **only after the telemetry emulator stops** and writes a new run under `state/v101-photo-tiny-emu`, without overwriting the original telemetry or frozen logs. The QA delivers 9×7 photo fixtures to both the 4× graph and application-specific 2× path, logging JNI start, 1-tile completion and PNG output. It is a runtime smoke test, not larger-photo quality/performance proof. Do not launch another emulator against an active suite without explicit coordination.
