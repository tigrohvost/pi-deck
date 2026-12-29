# Compatibility matrix

## 0.3.0-alpha41

| Component | What changed | Evidence and limits |
|---|---|---|
| Android and Pi | Version code 49, min API 26, arm64-v8a, runtime contract 67, Pi 1.12.0 | Local upgrade package uses the same application ID. The CPU metadata contract permits both pools to report `auto` together. |
| llama.cpp b13159 | Rank permitted online cores, cap prompt and generation pools at 8 and 5, use hexadecimal masks | On SM-S918B, the Android shell probe reported 0xf8 / 0xff. App cpusets may differ. If online or allowed CPU data is missing, the OS schedules the workers. |
| Calibration | Manual start, automatic comparison and selection | Two timed 16-token requests per option after warmup. The alpha41 calibration runner on Android 17 measured 1219, 1286 and 1849 ms with 5, 4 and 2 threads on LFM2.5 2.6B QAD. One short run under ADB, no installed-app upgrade or sustained throughput claim. |
| Tarkh 2.4.2 | Both pinned ARM64 executables. DotProd and FP16 required. i8mm preferred | The baseline executable displayed help on SM-S918B. Full inference on a CPU without i8mm remains unverified. Default SM-S918B profile retains CPU at five threads and 16K or higher. |
| Memory | Track per-window RSS if available. Sample Android system memory separately | The shell probe read RSS from a child on SM-S918B. Actual app visibility depends on firmware. Auto only changes the window before a cold Qwen4 launch. Manual settings survive upgrade. 32K and 64K remain experimental. |
| Temperature | Use the lowest available cluster clock cap and Android thermal status | A clock cap alone does not establish overheating. Optional dispatch pacing still waits at most 60 seconds. |

## 0.3.0-alpha40

| Component | Version | Verification |
|---|---|---|
| π//DECK | 0.3.0-alpha40, version code 48, runtime contract 66 | Android API 26+, arm64. In-place upgrade from alpha39 on SM-S918B running Android 17. 23 UI and 2 telemetry tests passed on the device |
| Termux and Termux:API | F-Droid 0.118.3 and 0.54.1 | Both APKs match the trusted signer. The API add-on is optional for wake locks |
| Pi | @earendil-works/pi-coding-agent 1.12.0 | npm tarball integrity, CLI version and real JSONL RPC tests. The CLI requires Node.js 22.19.0 or newer |
| Termux packages | Node.js 26.15.1, npm 12.2.3, Python 3.14.11, Git 2.98.0 | Versions observed on the phone. The installer resolves packages through Termux, so these are examples rather than exact pins |
| Qwen4 | Tarkh 2.4.2, 16,384 tokens by default, optional 32K and 64K | Startup and window selection tested on SM-S918B. Recall at 32K and 64K remains unverified |
| Other native runtimes | llama.cpp b13159 with project patches, model-specific sidecars | See [the native manifest](../app/src/main/assets/native-runtime.json) for the build, patch and file hashes |
| Model catalog | Schema 2, nine entries | [The catalog](../app/src/main/assets/models-v2.json) records model-specific constraints. A listed model may still be experimental |

The native APK and Termux packages have different upgrade paths. Installing a
new π//DECK APK refreshes the app-owned runtime and pinned Pi as needed.
An ordinary runtime update keeps system packages in Termux unchanged.
If Node.js reports a missing versioned ICU library after an upgrade, refresh
the Termux package index and update Node.js, npm and libicu together. Upgrade
libxml2 as well when installed. Verify that both `node -v` and
`~/.pideck/runtime/bin/pi --version` succeed.

## Archived alpha13 measurements

The following results describe the older configuration and should only be
used for historical comparisons.

| Component | Activated contract | Current evidence |
|---|---|---|
| PI//DECK | 0.3.0-alpha13, runtime contract 56, Android API 26+, arm64-v8a | host barriers plus exact debug-APK acceptance on SM-S918B: READY, exact answer, approved shell UUID, diagnostics, background/resume, zero observed crash/LMK |
| Termux | package `com.termux`, version >=0.118.0 | signer allowlist; F-Droid 0.118.3 device smoke |
| Termux:API | `com.termux.api` >=0.50.1, same signer | 0.53.0 device smoke; optional wake-lock |
| Node.js | >=22.19.0 | exact Pi package engine requirement; v26.4.0 device smoke |
| Pi | `@earendil-works/pi-coding-agent` 0.82.1 | npm integrity, gitHead, shrinkwrap, exact device CLI |
| Pi RPC | JSONL mode from Pi 0.82.1 | fixture/types plus real `PIDECK_OK` device turn |
| llama.cpp | Android arm64 b10092 + checksum-pinned `pideck-affinity1`, plus isolated Nanbeige fork c6640a1 | exact source/patch/toolchain pins + per-ELF SHA-256; kernel-verified decode/batch affinity; flavor-bound foreground adoption and health/models/Jinja/API-key checks |
| Model catalog | schema 2, catalog 2026.08.23.1 | build and strict Java/Python parser validation |
| Qwen3.5 0.8B/2B/4B/9B | experimental | 2B app-private SHA/server/Pi smoke passed; full admission incomplete |
| LFM2.5 2.6B QAD Q4_0 | experimental, first automatic profile when capacity permits | exact official artifact on b10092; SM-S918B 16.47 tok/s @128 and 15.71 @192, valid `read` → correct `edit` → final-answer loop with reasoning cap 256; full 28-task suite incomplete |
| LFM2.5 2.6B Q4_K_M | candidate, manual selection only | exact b10092 comparison measured 12.32 tok/s @192 |
| Ministral 3 3B / Nanbeige4.2 3B | candidate, manual selection only | both downloads and private SHA installs passed; Ministral also passed startup and exact-response smoke, while full suites and Nanbeige inference remain pending |
| Android 16 / API 36 / 12 GiB | Samsung SM-S918B | upgrade migration, Russian/English UI, per-answer exact speed, agent-authored Python and agent-run test, app-owned inference, RPC rebind and exact Pi 0.82.1 smoke |

The runtime probe requires exact Pi, a compatible Node semantic version and the
exact app-owned llama build contract before `READY`. Build-time verification
checks every bundled ELF against `native-runtime.json`; runtime adoption then
requires authenticated exact-model health. Termux does not need a second
`llama-cpp` package. Unknown model IDs fail; recommendation is an explicit UI
choice based on available memory, low-memory state and storage preflight.

Unmeasured 4/6/8/12/16 GiB tiers are not claimed supported. They remain
experimental until pseudonymous reports are committed beneath
`benchmarks/suite-v1/`.
