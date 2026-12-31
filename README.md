<p align="center">
  <img src="assets/icons/appicon.png" width="96" alt="localnpuAi app icon" />
</p>

<h1 align="center">localnpuAi</h1>

<p align="center">
  On-device Android AI client featuring <strong>dual Qualcomm Hexagon NPU engines</strong><br />
  (ExecuTorch QNN <code>.pte</code> LLMs + Nightmare Mobile SD/DiT <code>.zip</code> image generation),<br />
  plus local <strong>GGUF</strong> (CPU/Vulkan) and <strong>LiteRT-LM</strong> runtimes.
</p>

> **Fork Notice:** `localnpuAi` is an independent Android-first fork of [PrivateLM (`cross-platform-llm-client`)](https://github.com/orailnoor/cross-platform-llm-client) by **@orailnoor**. Existing package IDs, MethodChannels, and public storage folders are preserved so in-place updates keep your downloaded models and chat history intact. See [Credits & Attribution](#credits--attribution) for the full list of upstream projects.

---

## Highlights

- **Hexagon NPU LLM Engine (`com.privatelm/npu_llm`)** — Runs precompiled ExecuTorch QNN `.pte` language models through a bundled `qnn_llama_runner` (ExecuTorch `a1430ab` / `1.8.0`) and matched QAIRT `v2.44.0.260225` runtime libraries spanning **Hexagon V68 · V69 · V73 · V75 · V79 · V81** (Snapdragon 888 through 8 Elite Gen 5).
- **Hexagon NPU Image Generation (`com.privatelm/nightmare_sd`)** — Integrates Nightmare Mobile's QNN `.zip` Stable Diffusion and DiT backend with `/imagine` prompts and an inline Chat image drawer.
- **Additional Local Runtimes** — Supports GGUF models on CPU/Vulkan (`llama_flutter_android`), LiteRT-LM models (`flutter_litert_lm`), and `stable-diffusion.cpp` (`sd_flutter_android`), alongside Hive-backed local persistence and optional cloud API providers.
- **iOS 26 Liquid Glass UI** — Redesigned interface (`lib/core/theme.dart`, `lib/core/ui.dart`, `lib/views/home_view.dart`) with Light / Dark / System **Appearance**, hardware-aware NPU details under **Settings → GGUF, LiteRT & .pte**, and a streamlined **About** screen containing only **Device** and **Logs**.

---

## Verified Benchmark & VTCM Compatibility

Tested on **Realme GT 6** (`SM8635` / Snapdragon 8s Gen 3 / Hexagon V73 / **4 MB VTCM**):

| Metric | Measured Value |
| --- | --- |
| Model bundle | `hybrid_llama_qnn.pte` (Qwen3-0.6B) |
| Context / prefill | `max_context_len = 512`, `prefill_ar_len = 64` (max prompt `448` tokens) |
| Decode throughput | **~32–34 tok/s** |
| Peak memory (RSS) | **~690 MiB** |
| Runtime pack | `qairt-2.44.0.260225-et-a1430ab-v68-v81-1` (22 entries in `assets/npu_llm_qnn.zip`) |

> **Important — VTCM Size Must Match Your SoC:**  
> Precompiled `.pte` QNN bundles are bound to both **Hexagon architecture** and **VTCM memory budget**. For example, `SM8450` (V69) and `SM8550` (V73) both use **8 MB VTCM** and will **not** load on `SM8635`'s **4 MB VTCM**. `NpuLlmPlugin` checks hardware compatibility and surfaces explicit VTCM vs. architecture errors (including `QnnDsp <E>` diagnostics).

### Supported Hexagon Architectures (`DeviceProbe` / `NpuLlmPlugin`)

| SoC Family | Marketing Name | Hexagon Arch | VTCM | `.pte` LLM Runtime |
| --- | --- | :---: | :---: | :---: |
| `SM8350` | Snapdragon 888 / 888+ | V68 | — | Bundled (`v2.44.0.260225`) |
| `SM8450` / `SM8475` | Snapdragon 8 Gen 1 / 8+ Gen 1 | V69 | 8 MB | Bundled (`v2.44.0.260225`) |
| `SM8550` / `QCS8550` / `QCM8550` | Snapdragon 8 Gen 2 | V73 | 8 MB | Bundled (`v2.44.0.260225`) |
| `SM8635` | Snapdragon 8s Gen 3 | V73 | **4 MB** | Bundled (`v2.44.0.260225`) |
| `SM8735` | Snapdragon 8s Gen 4 | V73 | 8 MB | Bundled (`v2.44.0.260225`) |
| `SM7675` | Snapdragon 7+ Gen 3 | V73 | — | Bundled (`v2.44.0.260225`) |
| `SM8650` | Snapdragon 8 Gen 3 | V75 | 8 MB | Bundled (`v2.44.0.260225`) |
| `SM8750` | Snapdragon 8 Elite | V79 | 8 MB | Bundled (`v2.44.0.260225`) |
| `SM8850` / `SM8845` | Snapdragon 8 Elite Gen 5 / 8 Gen 5 | V81 | 8 MB | Bundled (`v2.44.0.260225`) |

`SM8975` (V85) is also listed in Nightmare SD's `QnnPack` for on-demand QAIRT 2.51 runtime download.

---

## Architecture & Runtime Isolation

```mermaid
flowchart TD
    UI["Flutter UI (Liquid Glass)<br/>home_view · chat_view · model_view · settings_view"]
    SVC["Dart Services<br/>NpuLlmService · NightmareSdService · InferenceService"]
    NPULLM["NpuLlmPlugin.kt<br/>com.privatelm/npu_llm (+ /stream)"]
    NSD["NightmareSdPlugin.kt<br/>com.privatelm/nightmare_sd (+ /progress)"]
    PLUGINS["Local Flutter Plugins<br/>llama_flutter_android · flutter_litert_lm · sd_flutter_android"]
    RT_LLM["ExecuTorch a1430ab qnn_llama_runner<br/>filesDir/npu_llm_runtime (QAIRT v2.44.0.260225)"]
    RT_SD["Nightmare Mobile BackendProcess<br/>libstable_diffusion_core.so · foxlet-release.aar (QAIRT 2.51)"]
    MODELS["Public Model Storage<br/>/storage/emulated/0/Download/PrivateLM/{llm,npu_llm,sd_models}"]

    UI --> SVC
    SVC --> NPULLM
    SVC --> NSD
    SVC --> PLUGINS
    NPULLM --> RT_LLM
    NSD --> RT_SD
    RT_LLM --> MODELS
    RT_SD --> MODELS
    PLUGINS --> MODELS
```

### Dual NPU Engine Details

1. **NPU LLM (`android/app/src/main/kotlin/com/orailnoor/privatelm/npu/NpuLlmPlugin.kt`)**
   - Uses `libqnn_llama_runner.so` & `libqnn_executorch_backend.so` from `nativeLibraryDir` (SELinux execute-safe under Android W^X).
   - Unpacks the 22-entry `assets/npu_llm_qnn.zip` (`V68–V81` stubs/skels/calculators + `libQnnHtp.so`, `libQnnHtpPrepare.so`, `libQnnSystem.so`, `libqnn_executorch_backend.so`) into `filesDir/npu_llm_runtime` with `chmod 755` and a `.runtime_version` stale-wipe marker (`qairt-2.44.0.260225-et-a1430ab-v68-v81-1`).
   - Sets isolated `LD_LIBRARY_PATH` and `;`-separated `ADSP_LIBRARY_PATH` starting with `filesDir/npu_llm_runtime` — intentionally separate from Nightmare SD's `qnnruntime`.
   - Omits `--kv_updater` (not supported by the `a1430ab` runner), cleans `<|im_start|>assistant` markers from `outputs.txt`, and surfaces explicit VTCM / Hexagon arch errors.
   - `libQnnHtpPrepare.so` is bundled for completeness, though it is optional for precompiled `.pte` restore-mode inference.

2. **NPU Image Generation (`NightmareSdPlugin.kt`)**
   - Wraps `BackendProcess.kt`, `DeviceProbe.kt`, `ModelCatalog.kt`, `QnnPack.kt`, and `UnixHttpConnection.kt` with `libstable_diffusion_core.so` and `foxlet-release.aar`.
   - Reuses SHA-256-matching QAIRT 2.51 libraries from `nativeLibraryDir` and fetches only missing per-arch files on demand.

3. **Local Plugin Backends (`local_plugins/`)**
   - `llama_flutter_android` — `llama.cpp` GGUF inference (CPU/Vulkan) via `dependency_overrides`.
   - `flutter_litert_lm` — Google LiteRT-LM on-device inference (CPU / OpenCL GPU / NPU).
   - `sd_flutter_android` — Native `stable-diffusion.cpp` submodule backend.

### Preserved Identifiers & Storage Layout

These paths and identifiers stay fixed so in-place `adb install -r` upgrades preserve all user data:

| Item | Value |
| --- | --- |
| `applicationId` | `com.orailnoor.privatelm` |
| Pub package name | `localnpuai` (`pubspec.yaml`) |
| NPU LLM channels | `com.privatelm/npu_llm`, `com.privatelm/npu_llm/stream` |
| NPU SD/DiT channels | `com.privatelm/nightmare_sd`, `com.privatelm/nightmare_sd/progress` |
| GGUF / LiteRT models | `/storage/emulated/0/Download/PrivateLM/llm` |
| NPU `.pte` LLM bundles | `/storage/emulated/0/Download/PrivateLM/npu_llm` |
| NPU SD/DiT `.zip` models | `/storage/emulated/0/Download/PrivateLM/sd_models` |

If All Files Access (`MANAGE_EXTERNAL_STORAGE`) is denied, `StoragePaths.kt` falls back to app-private directories (`app_flutter/models`, `app_flutter/npu_llm`, `filesDir/sd_models`). Executable `.so` libraries always stay in internal app storage (`nativeLibraryDir` / `filesDir`).

---

## Building Android (`arm64-v8a`)

### Prerequisites

- **Flutter SDK** `3.x` (Dart `>=3.3.0 <4.0.0`)
- **Android SDK** (`minSdk 28`, AGP `9.1.1`, Kotlin `2.4.10`, Java `17` compile target)
  - Install **`ndk;29.0.14206865`** and **`cmake;3.22.1`** via `sdkmanager`.
  - Gradle auto-installs `ndk;28.2.13676358` and `build-tools;36.0.0` if required by plugin subprojects.
  - The NDK's bundled `glslc` compiles Vulkan shaders for `libggml-vulkan.so` — no standalone `shaderc` install is needed.
- **Prebuilt NPU binary archive** (`privatelm-npu-binaries.zip`, `~94 MB`) — hosted on the [`npu-binaries-v1` GitHub Release](https://github.com/sickooof/localnpuAi/releases/tag/npu-binaries-v1) (kept out of Git history so clones stay lightweight). Both helper scripts download, verify its SHA-256 checksum, and extract:
  - `android/app/libs/foxlet-release.aar`
  - `android/app/src/main/assets/npu_llm_qnn.zip` (22 entries)
  - `android/app/src/main/assets/ditlibs/` and `android/app/src/main/assets/npu/`
  - `android/app/src/main/jniLibs/arm64-v8a/*.so` (`libqnn_llama_runner.so`, `libqnn_executorch_backend.so`, `libstable_diffusion_core.so`, `libomp.so`)
  - *Note:* GGUF (CPU/Vulkan), LiteRT-LM, and cloud API features work even without the NPU pack. The two Hexagon NPU engines require it.
  - *Licensing:* The archive contains third-party compiled binaries (Qualcomm QAIRT `v2.44.0.260225`, PyTorch ExecuTorch `a1430ab`, and Nightmare Mobile artifacts) subject to their respective upstream terms.
- **Consistent signing key** — configure `android/key.properties` (from `android/key.properties.example`), or place your debug keystore at `~/.android/debug.keystore` and set `PRIVATELM_ALLOW_DEBUG_RELEASE_SIGNING=true` for personal builds. Never commit keystore files or `key.properties`.

### Linux / macOS (bash)

```bash
# 1. Initialize nested submodules (stable-diffusion.cpp -> ggml, libwebm, libwebp, sdcpp-webui)
git submodule update --init --recursive

# 2. Download, SHA-256 verify, and extract prebuilt NPU binaries
./scripts/fetch_npu_binaries.sh
# (Or pass a local copy: ./scripts/fetch_npu_binaries.sh /path/to/privatelm-npu-binaries.zip)

# 3. Fetch Dart/Flutter dependencies
flutter pub get
# If Flutter 3.50+ auto-adds platform globs to analysis_options.yaml, revert it:
git checkout -- analysis_options.yaml

# 4. Build arm64-v8a release APK (using debug keystore for local testing)
PRIVATELM_ALLOW_DEBUG_RELEASE_SIGNING=true flutter build apk --release --split-per-abi --no-pub
```

### Windows (PowerShell)

```powershell
# 1. Initialize nested submodules (stable-diffusion.cpp -> ggml, libwebm, libwebp, sdcpp-webui)
git submodule update --init --recursive

# 2. Download, SHA-256 verify, and extract prebuilt NPU binaries
.\scripts\fetch_npu_binaries.ps1
# (Or pass a local copy: .\scripts\fetch_npu_binaries.ps1 -ArchivePath C:\path\to\privatelm-npu-binaries.zip)

# 3. Fetch Dart/Flutter dependencies
flutter pub get
# If Flutter 3.50+ auto-adds platform globs to analysis_options.yaml, revert it:
git checkout -- analysis_options.yaml

# 4. Build arm64-v8a release APK (using debug keystore for local testing)
$env:PRIVATELM_ALLOW_DEBUG_RELEASE_SIGNING = "true"
flutter build apk --release --split-per-abi --no-pub
```

### Output & Device Install

The verified baseline output is:

```
build/app/outputs/flutter-apk/app-arm64-v8a-release.apk
```

- Size: **~164.4 MB** (`156.8 MiB`)
- Bundled NPU LLM archive: `assets/npu_llm_qnn.zip` (22 entries)
- Native libraries: 30 `.so` files in `lib/arm64-v8a/`

Install in place without wiping models or chats, and inspect NPU logs over USB:

```bash
adb install -r build/app/outputs/flutter-apk/app-arm64-v8a-release.apk
adb logcat -s NpuLlmPlugin NightmareSdPlugin
```

> Release builds fail by default if neither `android/key.properties` nor `PRIVATELM_ALLOW_DEBUG_RELEASE_SIGNING=true` is set. Android requires the same signing certificate across upgrades to allow `adb install -r`.

### GitHub Actions (Cloud Builds & Releases)

[`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml) builds and verifies `app-arm64-v8a-release.apk` automatically on `ubuntu-latest` (on manual **Run workflow**, `v*` tag pushes, or `main` pushes touching app/native/build files):

- Automatically initializes submodules, runs `./scripts/fetch_npu_binaries.sh`, verifies the APK contains 22 entries in `assets/npu_llm_qnn.zip`, and uploads the APK + `.sha256` checksum as a workflow artifact.
- Configure these four repository secrets (**Settings → Secrets and variables → Actions**) for signed release builds:
  - `ANDROID_KEYSTORE_BASE64` — base64-encoded `.jks` keystore (`base64 -w0 localnpuai-release.jks`)
  - `ANDROID_KEYSTORE_PASSWORD`
  - `ANDROID_KEY_ALIAS`
  - `ANDROID_KEY_PASSWORD`
- Pushing a **`v*`** tag (e.g., `v1.0.8`) with those secrets set automatically publishes the signed APK and checksum to a GitHub Release. Without secrets (e.g., on forks), the workflow still builds a clearly labeled debug-signed test artifact and never publishes it as a release.

---

## Credits & Attribution

`localnpuAi` builds directly on the work of these open-source authors and projects:

- **[PrivateLM (`cross-platform-llm-client`)](https://github.com/orailnoor/cross-platform-llm-client)** by **@orailnoor** — Upstream Flutter AI client, Hive persistence, cloud API abstractions, and base local inference architecture (MIT License).
- **[Nightmare Mobile](https://github.com/AbrahamPaulJ/nightmare-mobile)** by **@AbrahamPaulJ** — Qualcomm Hexagon NPU Stable Diffusion / DiT backend (`DeviceProbe`, `BackendProcess`, `ModelCatalog`, `QnnPack`, `UnixHttpConnection`, `libstable_diffusion_core.so`, and `foxlet-release.aar`).
- **[snapdragon-npu-llm](https://github.com/avisre/snapdragon-npu-llm)** by **@avisre** — ExecuTorch QNN `qnn_llama_runner` integration pattern and Hexagon NPU LLM documentation.
- **@K9FxNa** (Hugging Face) — Reference ExecuTorch QNN `.pte` model bundles (`K9FxNa/Qwen3-0.6B-SM8550-Hybrid`, `K9FxNa/Qwen3-0.6B-SM8450-Hybrid`).
- **[Llama-Flutter (`llama_flutter_android`)](https://github.com/dragneel2074/Llama-Flutter)** by **@dragneel2074** — Android Flutter plugin wrapping `llama.cpp` for local GGUF CPU/Vulkan inference (MIT License).
- **[llama.cpp](https://github.com/ggml-org/llama.cpp)** by **ggml-org** — Core GGUF inference engine.
- **[PyTorch ExecuTorch](https://github.com/pytorch/executorch)** (`a1430ab` / `1.8.0`) — On-device LLM compilation and `qnn_llama_runner`.
- **Qualcomm AI Runtime (QAIRT)** (`v2.44.0.260225` & `2.51`) — Hexagon HTP runtime libraries and DSP execution stack.
- **[locally-uncensored](https://github.com/PurpleDoubleD/locally-uncensored)** by **@PurpleDoubleD** — Companion local AI project explored alongside this build.
- **[stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp)** by **@leejet** — Native C/C++ Stable Diffusion engine submodule in `local_plugins/sd_flutter_android`.
- **[flutter_litert_lm](https://github.com/songhieu/flutter_litert_lm)** by **@songhieu** — Local Flutter plugin for Google's LiteRT-LM runtime.

---

## License

MIT — see [LICENSE](./LICENSE).
