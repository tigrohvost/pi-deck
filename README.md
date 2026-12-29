<div align="center">

# π//DECK

**An on-device coding agent for Android**

English · [Русский](README.ru.md)

**[Download APK from GitHub Releases](https://github.com/tigrohvost/pi-deck/releases)** · [Changes in 0.3.0-alpha41](CHANGELOG.md)

Android 8+ · arm64 · Termux from F-Droid · English and Russian

</div>

Ask π//DECK to trace a function, fix a bug or run a project's tests. The language model runs on your phone. [Pi](https://github.com/earendil-works/pi) works with your files and tools in Termux. Inspect tool calls, approve changes or stop a task. No root or cloud model is required.

[Get started](#get-started) · [Models](#models) · [Qwen4](#qwen4) · [Access and privacy](#access-and-privacy) · [Development](#development)

| Console | Core | Sessions |
|:--:|:--:|:--:|
| <img src="docs/screenshots/alpha32-console.png" alt="A page lookup, the model’s answer and live phone metrics" width="250"> | <img src="docs/screenshots/alpha32-core.png" alt="Qwen4 in Agent mode with a 16K context window" width="250"> | <img src="docs/screenshots/alpha32-sessions.png" alt="Title search with the current conversation above earlier sessions" width="250"> |

- **Console** shows the current phase, elapsed time and a single Stop control. Queue your next prompt while a task runs. Successful calls fold into a group. Tap an action for details or expand the sources and file changes under the answer.
- **Measurements** open when you tap a graph or the model name under an answer. Prompt processing and generation use separate scales. Speed includes reasoning and the visible answer. The ≈ sign marks a live estimate. The details show the time to first fragment, first visible text and tool duration. Graphs cover up to two minutes.
- **Core** lets you switch models, choose **Chat** for answers without tools or **Agent** for project work, and adjust access, language, theme and text size. Tap the model name in Console to switch installed profiles. The catalog shows the latest measured rate on this phone for a given model and context window.
- **Sessions** lets you search loaded titles and resume a conversation. Load older conversations in batches of 12. **+ New** keeps the previous conversation in history. To clear the history, choose **Clear all** above the search field and confirm. This permanently deletes the active session and the archive too.

## Get started

You need an arm64 phone with Android 8 or later (API 26), internet access for setup and enough storage for the model. The APK contains the inference engines. Model weights are a separate download.

1. Install [Termux from F-Droid](https://f-droid.org/packages/com.termux/) (0.118.0 or later) and open it once. π//DECK checks the F-Droid signature.
2. Install and open **pi-deck.apk**. Tap **Grant link** to allow the Termux `RUN_COMMAND` permission.
3. Tap **Copy + open**. Review the generated command, paste it into Termux and run it. Grant the requested storage access, return to π//DECK and tap **Test link**.
4. Review **Agent access**. Tap **Allow access**, then **Install core** to set up Pi, Node.js, Python and Git in Termux.
5. In **Core**, download the recommended model or select a matching GGUF file. Follow the prompts to verify and install it. For Qwen4, use the [two-file import](#qwen4).
6. In Termux, place a copy of your project under `~/.pideck/workspace/`. Choose **Agent** in **Core** and try this in **Console**.

> Find the project's entry point. Show the file and line number, then explain what happens at startup. Leave the files unchanged.

**Upgrading?** Install over the existing app with the same signing key. Uninstalling π//DECK removes its private model copies. See the [upgrade notes](docs/release-process.md).

## Models

The [catalog](app/src/main/assets/models-v2.json) has nine text profiles. π//DECK recommends LFM2.5 when memory and storage allow, otherwise Qwen3.5 0.8B. Open **Core → Other models** for the full list. These profiles are experimental and results vary by device.

| Starting point | Model | Installed weights |
|---|---|---:|
| Limited memory | Qwen3.5 0.8B Q4_0 | 537 MiB |
| Everyday project work | LFM2.5 2.6B QAD Q4_0 | 1.48 GiB |
| Larger model, manual import | Qwen4 35B-A3B · Tarkh M-Compact | 13.02 GiB |

π//DECK checks the files against their expected SHA-256 hashes and installs a private copy. Allow space for both the original download and the private copy, plus installation overhead.

### Qwen4

Qwen4 runs on Tarkh 2.4.2. It requires arm64 with DotProd and FP16 and substantial free RAM. The app selects the optimized build on CPUs with i8mm and the baseline build on other compatible devices. The two files and their installed copies together take about 26 GiB.

1. Download `Qwen4-35B-A3B-Tarkh-v2-M.tarkh` and `qwen4_ple.tarkh` from the [pinned third-party conversion](https://huggingface.co/RTorney/Qwen4-35B-A3B-Tarkh-Mobile-v2/tree/864e589c3ff1877f57b3a18b12765739a320ed2a) into `Download/PiDeck/Tarkh/`.
2. In **Core**, open the Qwen4 model card, tap **Install and select** and select **both files at once**.

New installations start in Auto at **16K**. After observed memory pressure, Auto can select 12K, 8K or 4K on the next cold launch. Previously saved manual sizes are preserved. To opt in, open **Core → Context sizing**. In **Core**, choose 16K or the experimental 32K and 64K windows. Older 4K, 8K and 12K selections remain in effect until changed. The 32K window uses dense attention. At 64K the engine can spill part of the cache to storage and miss details in the history. Changing the size restarts the active engine. Updates preserve your selection. The window includes instructions, history, tool results and the reply. [Context and memory notes in Russian](docs/alpha31.md)

### Tuning for a phone

Open **Core → System status** to see the chipset, detected Arm features, CPU groups and GPU. Model details show peak RSS if Android permits sampling the child process. The observed peak only covers requests already run. A full window can require more RAM.

Stop the core, open **Core → Performance → Auto calibration**, tap **Compare** and keep the screen open. GGUF profiles compare up to three thread counts. Qwen4 compares CPU and Tarkh auto mode. The local test uses 16-token requests without session history or tools. An improvement above 5% selects the faster setting for the next launch of this model and window. Cancellation and incomplete runs preserve previous settings.

## Access and privacy

**Confirm changes** is the default. Review commands and edits before approving them. Denying a request or letting it expire stops further tool calls for that task. Earlier changes remain in place.

- **Read only** disables shell commands and file edits. Web tools remain available.
- **Autonomous** grants 30 minutes of access for ordinary commands and edits without individual prompts. Commands run with Termux permissions and can reach files outside the workspace.
- Web search, page retrieval and weather tools send queries, URLs or place names to external services. Termux commands can also send data over the network. Choose **Chat** to disable agent tools.

[Security model](docs/security-model.md)

## Development

The Android app (version code 48) runs the model and stores verified weights. Pi 1.12.0 manages tools and sessions in Termux. An authenticated bridge connects them over `127.0.0.1`.

The agent can open a single requested page without a separate model call to choose a tool. If a second source is slow, ordinary searches flag partial results. Explicit two-source requests keep the full time budget. [Implementation notes in Russian](docs/alpha32.md)

Run the runtime and tooling tests from the repository root with Python 3 and Node.js 22.19 or later.

```sh
python3 -B -m unittest discover -s tests/runtime
python3 -B -m unittest discover -s tests/tools
node --test tests/extensions/*.test.mjs
```

For a local Gradle build, use JDK 21 and Android SDK Platform 35. The native libraries are excluded from Git. On Linux x86-64, set `ANDROID_HOME` to the SDK directory. The build uses two NDK versions. The [Tarkh installer](tools/vendor_tarkh_android.sh) extracts both the baseline and i8mm libraries from a pinned upstream APK. Gradle checks the libraries against the [native manifest](app/src/main/assets/native-runtime.json).

```sh
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" \
  "platforms;android-35" "ndk;27.1.12297006" "ndk;28.2.13676358" "cmake;3.22.1"
export ANDROID_NDK_ROOT="$ANDROID_HOME/ndk/27.1.12297006"
export PIDECK_NANBEIGE_NDK_ROOT="$ANDROID_HOME/ndk/28.2.13676358"
export PIDECK_K2_NDK_ROOT="$PIDECK_NANBEIGE_NDK_ROOT"
export PIDECK_PRISM_NDK_ROOT="$PIDECK_NANBEIGE_NDK_ROOT"
./tools/vendor_llama_android.sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```

[Changelog](CHANGELOG.md) · [Model admission](docs/model-admission.md) · [Release process](docs/release-process.md) · [Original design guide in Russian](docs/art-bible.ru.md) · [Illustrated PDF, alpha21](output/pdf/pi-deck-art-bible.ru.pdf)

## License

The application code is licensed under [MIT](LICENSE). Model weights and third-party components have their own licenses.
