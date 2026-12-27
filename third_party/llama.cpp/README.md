# llama.cpp Android runtime

PI//DECK rebuilds the Android arm64 CPU runtime from
[`ggml-org/llama.cpp`](https://github.com/ggml-org/llama.cpp) tag `b13159`
(commit `fad91a8eef6b7363a6f45d06579c993158ed5067`) plus the pinned
`pideck-repack1` patch set in [`patches/`](patches/).

Source archive:

`https://github.com/ggml-org/llama.cpp/archive/refs/tags/b13159.tar.gz`

SHA-256:

`9179e4df3e4f584360c4cad75ff0166163f10820ce4a7db2a0a4355c66ff1149`

Upstream `b13159` already enables Android `sched_setaffinity`, attaches CPU
thread pools in `llama-server`, and adds native `LFM3`, `MiniCPM5`, `Nanbeige`,
and `Qwen3.5` parsers plus `--no-warmup` and per-request `reasoning_budget_tokens`.
The first patch (`0004-b13159-android-affinity-retry.patch`) retries transient
`EINVAL` from Android `sched_setaffinity` during thread-pool startup. The second
(`0005-b13159-android-persistent-repack-cache.patch`) adds an opt-in persistent
file-backed `CPU_REPACK` weight cache (`PIDECK_REPACK_CACHE_DIR` /
`PIDECK_REPACK_CACHE_KEY`) so cold starts mmap verified repacked weights
read-only instead of re-reading and re-repacking the GGUF. Both patch bytes and
every produced ELF are checked by `verifyNativeRuntime`.

`tools/vendor_llama_android.sh` invokes the reproducible NDK 27.1/CMake 3.22.1
source build. The app packages baseline and optimized Arm CPU variants, and
llama.cpp selects the fastest compatible backend at runtime. The upstream MIT
license is reproduced in this directory.

Both executable and shared-library links use 16 KB maximum and common page
alignment. `verifyNativeRuntime` checks the arm64 ELF LOAD and RELRO boundaries
as well as the pinned bytes; APK ZIP alignment by itself is insufficient. The
runtime remains compatible with the 4 KB pages used by the SM-S918B test phone.

## Isolated Snapdragon Hexagon candidate

`tools/build_llama_snapdragon_android.sh` builds a separate HTP v73 probe from
the same b10092 source and affinity patches plus
`0003-hexagon-use-android-cmake-toolchain.patch`. It requires Android NDK
28.2.13676358, Android CMake 3.22.1, and the official Hexagon SDK 6.6.0.0 with
Hexagon Tools 19.0.07. The builder validates the source, SDK metadata, and patch
hashes before compiling:

```sh
PIDECK_HEXAGON_SDK_ROOT=/path/to/6.6.0.0 \
ANDROID_NDK_ROOT="$ANDROID_HOME/ndk/28.2.13676358" \
  ./tools/build_llama_snapdragon_android.sh
```

The output stays under `build/experimental/` and is never copied to
`app/src/main/jniLibs`. `tools/adb_hexagon_probe.py` stages it under an isolated
shell-owned directory, verifies a live `HTP0` v73 backend, and compares it with
a physically HTP-free CPU control. Promotion requires correct output, at least
2x prompt throughput, at least 0.95x decode throughput, and no crash. Until all
gates pass, Hexagon remains a reproducible experiment rather than an APK
runtime.

## Isolated Adreno OpenCL candidate

`tools/build_llama_opencl_android.sh` builds an isolated arm64 candidate from
llama.cpp `b10687` (`c841aeeb8bb2fe417038dadfa9b007cf1a9ef950`) with pinned
Khronos OpenCL-Headers and OpenCL-ICD-Loader sources. That tag includes the
upstream Qualcomm E031 compiler workaround needed by the Adreno 740 q6_K
matrix-multiplication path. The builder requires Android NDK 28.2.13676358 and
Android CMake 3.22.1, embeds the Adreno kernels, and produces `llama-bench`,
`llama-server`, and `test-backend-ops` for shell-owned device probes:

```sh
ANDROID_NDK_ROOT="$ANDROID_HOME/ndk/28.2.13676358" \
  ./tools/build_llama_opencl_android.sh
```

Run the filtered q6_K and FlashAttention backend correctness checks before any
performance sweep. `tools/adb_accelerator_probe.py` then compares a physically
OpenCL-free CPU control with partial and full offload under exact model-SHA and
thermal gates. The output is never copied into `app/src/main/jniLibs`; a failed
correctness check, crash, incomplete sweep, or decode ratio below the gate keeps
the production APK on its CPU runtime.

Pass both `--correctness-test q6-k-mul-mat` and
`--correctness-test flash-attention` to make those checks part of the atomic
report. If USB or a thermal gate interrupts a long sweep, `--resume` accepts
only the exact candidate, model SHA, test plan, and already completed sample
prefix; it reruns correctness before continuing.
