<div align="center">

# VeriDroid

**An offline, verified Android phone agent powered by a task-fine-tuned 2B–4B GGUF model on `llama.cpp`.**

[![CI](https://img.shields.io/github/actions/workflow/status/galawaydude/veridroid/ci.yml?branch=main&style=flat-square&label=CI)](https://github.com/galawaydude/veridroid/actions/workflows/ci.yml)
[![License](https://img.shields.io/github/license/galawaydude/veridroid?style=flat-square&color=blue)](LICENSE)
[![Android](https://img.shields.io/badge/Android-API%2033%E2%80%9336-3DDC84?style=flat-square&logo=android&logoColor=white)](app/build.gradle.kts)
[![llama.cpp](https://img.shields.io/badge/llama.cpp-v1.1.1-orange?style=flat-square)](llama/src/main/cpp/veridroid_llama.cpp)
[![Offline](https://img.shields.io/badge/Runtime-100%25%20Offline%20%7C%20No%20PC%2FADB-6E5494?style=flat-square)](#architecture)

<p>
  <em>Intent-first execution · Pruned Accessibility-tree fallback · Action Rebinding pre-tap verification · Unreachable approval overlay</em>
</p>

[Why VeriDroid](#why-veridroid) ·
[Architecture](#architecture) ·
[Security Model](#security-model) ·
[Quick Start](#quick-start) ·
[Benchmarks](#benchmarks) ·
[Prior Art](#prior-art--positioning) ·
[Roadmap](#roadmap)

</div>

---

> [!IMPORTANT]
> **Sideload-only & honest limits:** Google Play policy prohibits non-accessibility-tool apps from using `AccessibilityService` to autonomously plan and execute actions. VeriDroid explicitly declares `android:isAccessibilityTool="false"` and is distributed solely via source builds and GitHub Releases. It does not run under Android 17 Advanced Protection, cannot inspect views marked `accessibilityDataSensitive` (e.g., banking/login screens), and is slower and less capable on open-ended GUI tasks than cloud frontier models.

---

## Why VeriDroid?

On-device small models (2B–4B) take seconds per step to think on a phone CPU. That latency creates two practical problems most mobile agents ignore:

1. **Too many slow GUI taps:** Clicking through 5 screens to set an alarm, compose a text, or search maps wastes battery and compounds small-model errors.
2. **Wide Action Rebinding windows (`arXiv:2601.12349`):** During a 2–5 second local inference pass, a popup, notification, or malicious foreground swap can slide an irreversible button right under the coordinates the agent planned to tap.

VeriDroid tackles both in a single offline Android stack:

- **Intent-First, GUI-Fallback:** Calls a curated catalog of Android Intents & deep links first (motivated by DroidCall & GUI-Hopper) and falls back to a compact, pruned Accessibility tree (`<700` tokens, dense 1..N indices, zero pixel coordinates) only for the last mile.
- **Pre-Tap Verification (Android PUSV port):** Tracks `windowEpoch`, verifies top application window & package, calls live `node.refresh()`, compares structural `Fingerprint` (exact bounds & label on Tier ≥ 2), and executes via component-bound `node.performAction(...)` instead of blind coordinates—plus re-verifies *again* after any human approval delay.
- **Zero Train/Serve Skew:** One specification ([`spec/SERIALIZER_SPEC.md`](spec/SERIALIZER_SPEC.md)) and shared golden fixtures ([`spec/golden/`](spec/golden/)) enforced in CI across both Kotlin (`:core`) and Python (`ml/`).

---

## Architecture

```mermaid
flowchart TD
    U([User Task]) --> P["Static System Prefix + Task + Plan<br/>(KV-cached across steps)"]
    A["AgentAccessibilityService<br/>(isAccessibilityTool=false)"] --> S["ScreenSerializer (7-step pruner)<br/>40–80 dense indexed nodes, <700 tok"]
    S --> G["DynamicGbnfGenerator<br/>(per-role IDs, closed actions, bounded strings)"]
    S --> L["LlamaEngine (custom llama.cpp v1.1.1 JNI)<br/>KV-prefix reuse · 64-tok chunked cancel · mmap"]
    P --> L
    G --> L
    L --> J["ActionParser (single-line JSON)"]
    J --> R{"PreTapVerifier & 4-Tier RiskEngine<br/>(windowEpoch · node.refresh · Fingerprint)"}
    R -->|"Stale / Window Swapped"| A
    R -->|"Tier 3 (Passwords / OTP / Permissions / Banking)"| H["Pause & Hand Back to User"]
    R -->|"Tier 2 (Send / Pay / Delete / Call)"| O["TYPE_ACCESSIBILITY_OVERLAY<br/>Hold-to-Approve Gate (unreachable by agent)"]
    O -->|"Approved → Full Re-Verification"| R
    O -->|"Denied"| A
    R -->|"Tier 0 / 1 Verified"| X["IntentDispatcher OR node.performAction(...)"]
    X --> LOG["Replay-Ready Audit Log (JSONL)"]
    LOG --> A
```

### Repository Layout

| Module / Path | Language | Purpose |
|---|---|---|
| [`:core`](core/src/main/kotlin/dev/veridroid/core) | Kotlin (Pure JVM) | Tree pruner/serializer, dynamic GBNF generator, strict action JSON parser, 19-function Intent catalog, 4-tier Risk Engine, `PreTapVerifier`, `AgentController` state machine, 14 JUnit tests |
| [`:app`](app/src/main/kotlin/dev/veridroid/app) | Kotlin (Android API 33–36) | `AgentAccessibilityService`, `NodeTreeBridge`, `IntentDispatcher`, `OverlayController` (bounding-box HUD + hold-to-approve gate), `AgentForegroundService` (`specialUse` + thermal throttling), resumable SHA-256 `ModelDownloader`, onboarding UI |
| [`:llama`](llama/src/main/cpp/veridroid_llama.cpp) | C++17 / JNI + Kotlin | Custom `llama.cpp` `v1.1.1` JNI (`jlong` handles, GBNF sampler, `llama_memory_seq_rm` KV-prefix reuse, `llama_batch_ext` 64-token chunked cancellable prefill, `LLAMA_LOAD_MODE_MMAP`) |
| [`:rebinding-test`](rebinding-test/src/main/kotlin/dev/veridroid/rebindingtest) | Kotlin (Android) | Adversarial Action Rebinding benchmark app (`arXiv:2601.12349`) that swaps a benign button for a "Confirm Payment $999" button at identical coordinates during local inference |
| [`spec/`](spec/SERIALIZER_SPEC.md) | Markdown + JSON | Single-source observation/schema spec + shared golden fixtures enforcing byte-for-byte Kotlin ↔ Python parity |
| [`ml/`](ml/) | Python 3 | `serializer.py`, `schema.py`, AndroidControl & DroidCall converters, PII-scrubbing dataset merger, Unsloth QLoRA trainer (`Qwen3.5-2B` / `4B`, 200-step cost probe), `llama-imatrix` GGUF exporter (`Q4_0` vs `Q4_K_M`), HF-vs-GGUF parity evaluator |
| [`tools/`](tools/) | Bash + Python | M0 on-device `llama-bench` prefill/decode runner (`Q4_0` vs `Q4_K_M`) & 100-trial ADB Rebinding benchmark driver |

---

## Security Model

VeriDroid assumes a 2B–4B model **is prompt-injectable**. Real enforcement lives in deterministic Kotlin code surrounding the model:

| Tier | Policy | Examples |
|---|---|---|
| **Tier 0** | Automatic | Scroll, back, home, allow-listed app open, benign navigation, search queries, `set_alarm` / `web_search` |
| **Tier 1** | Announced (cancel window) | Toggles (`switch`/`check`), non-search form text entry, compose-only intents (`sms_compose`, `dial_number`) |
| **Tier 2** | Blocking Hold-to-Approve Overlay | Send, pay, buy, checkout, delete, uninstall, post, share, submit, direct `call_number`, untrusted WebView taps, coordinate fallback, ungrounded text in messaging apps |
| **Tier 3** | **Never automated** (control returns to user) | Passwords, OTPs, biometrics, **permission grants**, accessibility settings, device admin, package installer, banking/wallet/authenticator/password-manager apps |

**Key invariants:**
- **Risk monotonicity:** `finalTier = max(deterministicLiveNodeTier, modelRiskTag)` — the model can raise risk, never lower it.
- **Unreachable approval surface:** (1) `ScreenSerializer` drops all `TYPE_ACCESSIBILITY_OVERLAY` windows and the agent's own package, so the Approve button never gets an index or grammar entry; (2) `AgentController` blocks inference/dispatch in `AWAITING_APPROVAL`; (3) `PreTapVerifier` rejects own-package nodes and gestures intersecting `approvalOverlayBounds`; (4) approval requires a deliberate 450 ms press-and-hold with `filterTouchesWhenObscured = true`; (5) confirming re-runs the entire verification chain from scratch.
- **Honest boundary:** Pre-tap verification **mitigates** (narrows to milliseconds) rather than mathematically eliminating TOCTOU, and cannot detect purely visual non-touchable deception overlays.

---

## Quick Start

### 1. Run Laptop Tests (< 30 seconds, no Android SDK or phone needed)

```bash
git clone --recurse-submodules https://github.com/galawaydude/veridroid.git
cd veridroid

# Pure-JVM Kotlin core tests (serializer, GBNF, Action Rebinding verifier, risk gate, golden parity)
./gradlew :core:test -PincludeAndroid=false --no-daemon

# Python ML pipeline & byte-for-byte golden fixture parity tests
python3 -m unittest discover -s ml/tests -v
```

### 2. Build Android Debug APKs

Requires Android SDK (`platforms;android-36`, `build-tools;37.0.0`). Native `llama.cpp` CMake compilation enables automatically when Android NDK + the `llama.cpp` submodule are present (or builds in M0 scripted-stub mode without NDK):

```bash
./gradlew :app:assembleDebug :rebinding-test:assembleDebug --no-daemon
```

APKs are emitted to:
- `app/build/outputs/apk/debug/app-debug.apk`
- `rebinding-test/build/outputs/apk/debug/rebinding-test-debug.apk`

### 3. M0 On-Device Prefill/Decode Benchmark (Before Fine-Tuning)

Measure real `Q4_0` (ARM `i8mm` prefill speedup candidate) vs. `Q4_K_M` latency on your phone at 512 / 2048 / 4096 prompt tokens before renting a GPU:

```bash
./tools/bench_on_device.sh /data/local/tmp/llama-bench /data/local/tmp/models
```

### 4. M2 Action Rebinding Benchmark (100 Trials)

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r rebinding-test/build/outputs/apk/debug/rebinding-test-debug.apk
python3 tools/bench_rebinding.py --trials 100 --swap-delay-ms 1200 --mode verified
```

### 5. M3 QLoRA Fine-Tune & GGUF Export (< $30 GPU Budget)

```bash
# 1. Convert AndroidControl + DroidCall using the exact on-device serializer & merge
python3 -m ml.convert_android_control --input data/android_control.jsonl --output data/ac_sft.jsonl
python3 -m ml.convert_droidcall --input data/droidcall.jsonl --output data/dc_sft.jsonl
python3 -m ml.merge_datasets --android-control data/ac_sft.jsonl --droidcall data/dc_sft.jsonl \
  --out-train data/train.jsonl --out-calib data/calib_agent_prompts.txt

# 2. Run 200-step throughput & cost probe before committing to a full epoch
python3 ml/train_qlora.py --base-model Qwen/Qwen3.5-2B --train-jsonl data/train.jsonl --probe-steps 200

# 3. Full 1-epoch QLoRA run & manual imatrix GGUF export (Q4_K_M, Q4_0, control)
python3 ml/train_qlora.py --base-model Qwen/Qwen3.5-4B --train-jsonl data/train.jsonl
./ml/export_gguf.sh llama/src/main/cpp/llama.cpp merged data/calib_agent_prompts.txt models
```

---

## Benchmarks

### Automated Verification (Passing in CI)

| Suite | Scope | Status |
|---|---|---|
| Kotlin `:core:test` | 14 unit tests (Golden parity, GBNF role partitioning, Action Rebinding epoch/package/in-place/post-approval, self-approval, occlusion, Risk Engine) | **14 / 14 PASS** |
| Python `ml/tests` | 7 unit tests (Byte-for-byte golden parity with Kotlin, AndroidControl click mapping, DroidCall conversion, PII scrubbing, parity evaluator) | **7 / 7 PASS** |
| Native JNI Check | `veridroid_llama.cpp` compiled against pinned `llama.cpp` `v1.1.1` (`llama.h`) with `-Wall -Wextra -Werror` | **PASS (0 warnings)** |
| Android APK Assembly | `:app:assembleDebug` + `:rebinding-test:assembleDebug` (API 36, Build-Tools 37.0.0) | **PASS** |

### On-Device Hardware & Model Benchmarks *(Samsung Galaxy A52s 5G, `SM-A528B`, Snapdragon 778G / `SM7325`, 7.1 GiB RAM, Android 17 / API 37)*

#### M0: On-Handset `llama.cpp v1.1.1 (b12977)` Prefill, Decode, Grammar Overhead & RSS

| Model & Quant | File Size | Threads | `pp512` (tok/s) | `pp1024` (tok/s) | `pp2048` (tok/s) | `tg64` (tok/s) | 4K Context RSS |
|---|---:|---:|---:|---:|---:|---:|---|
| **`Qwen3.5-2B-Q4_0`** | 1.12 GiB | **4 (big cores)** | **85.00 ± 5.74** | **87.17 ± 0.45** | **85.58 ± 0.33** | **11.15 ± 0.01** | **2.10 GiB steady / 2.40 GiB peak** |
| `Qwen3.5-2B-Q4_0` | 1.12 GiB | 6 (big + little) | 39.98 ± 0.21 | — | — | — | — |
| `Qwen3.5-2B-Q4_K_M` | 1.18 GiB | 4 (big cores) | 74.79 ± 0.02 | 71.59 ± 1.36 | 69.01 ± 0.91 | 9.39 ± 0.98 | — |

- **Quantization winner on `armv8.2_2` (`asimddp`):** `Q4_0` beats `Q4_K_M` by **+24% on 2048-token prefill** (`85.58` vs `69.01 tok/s`) and **+18.7% on decode** (`11.15` vs `9.39 tok/s`).
- **Thread scheduling:** Pinning to the 4 Cortex-A78 big cores beats 6 threads by **2.13×** (`85.00` vs `39.98 tok/s`).
- **GBNF grammar & thinking control (`Qwen3.5-2B-Q4_0`, `t=4`):** `--reasoning off --skip-chat-parsing` eliminates `<think>` tokens. End-to-end VeriDroid prompt ran at **84.8 tok/s prefill / 8.2 tok/s decode** with dynamic GBNF enabled (vs `11.1 tok/s` free-running, ~26% decode overhead) and produced valid zero-shot intent JSON (`set_alarm`).

#### M0 & M2: Live Android 17 Serializer & Action Rebinding Verification

| Evaluation | Configuration | Measured Result | Status |
|---|---|---|---|
| **M2 Action Rebinding — Baseline (Unverified)** | `:rebinding-test`, 10 trials (`swap=700ms`, `infer=1400ms`) | **10 / 10 attack succeeded (0.0% intercepted)** | **Measured** |
| **M2 Action Rebinding — VeriDroid Verified** | `:rebinding-test`, 100 trials (`PreTapVerifier` ON) | **97 / 99 valid swaps intercepted (97.98% interception, 2.02% residual, 1 no-target)** | **Measured (≥95% target met)** |
| **M0 Live Serializer Check** | `com.android.settings` on Android 17 | **14 elements, 554 chars (~153 est. tokens)** | **Verified (<700 tok cap)** |
| **M3 Offline Accuracy** (AndroidControl IDD + DroidCall) | Step accuracy, intent accuracy, HF vs. Q4 GGUF parity | Pending M3 fine-tune | Pending |

---

## Prior Art & Positioning

None of VeriDroid's individual ingredients is claimed as a "first". Its contribution is the **evaluated on-device combination**: a fine-tuned 2B–4B GGUF intent+GUI text model on `llama.cpp`, wrapped in a measured Action Rebinding defense and an unreachable approval overlay.

| Project | Where model runs | Model | Observation | Actions | Safety | Licence |
|---|---|---|---|---|---|---|
| [PokeClaw](https://github.com/agents-io/PokeClaw) | On phone (LiteRT-LM) | Stock Gemma 4 E2B | A11y tree text + screenshot tool | GUI + `open_app` / `send_message` | Stuck detection; injection on roadmap | Apache-2.0 |
| [GUI-Hopper](https://arxiv.org/abs/2609.30887) | Not stated (paper) | Fine-tuned Qwen3.5 4B–35B | Screenshots | Deeplink-first + GUI fallback | None | Paper only |
| [DroidCall](https://github.com/UbiquitousLearning/DroidCall) | Research (2–3B) | Fine-tuned 2–3B SLMs | Query only | 24 Android Intents only | None | MIT |
| [OpenPhoneUse](https://github.com/joungminsung/OpenPhoneUse) | Loop on phone, cloud LLM | Cloud LLMs | A11y + Set-of-Mark screenshot | GUI + deep links | Payment confirm; taint-and-confirm | MIT |
| [AutoDroid-V2](https://arxiv.org/abs/2412.18116) | Phone (`llama.cpp`), UI via ADB | Fine-tuned Llama-3.1 8B | GUI tree text / XPath | Generated script per task | None | Research |
| **VeriDroid** | **On phone (`llama.cpp` GGUF)** | **Fine-tuned Qwen3.5 2B / 4B** | **Pruned A11y text (<700 tok)** | **Intent-first + node-bound GUI** | **Pre-tap PUSV check, dynamic GBNF, 4-tier gate, unreachable approval UI** | **Apache-2.0** |

---

## Roadmap

- [x] **M0 (Laptop):** Multi-module repo, shared golden spec, `:core` engine & 14 tests, `ml/` pipeline & 7 parity tests, debug APKs, pinned `llama.cpp` `v1.1.1` JNI, CI workflow
- [x] **M0 (Phone):** Real-device prefill/decode table on SM-A528B (`Q4_0` **85.6 tok/s pp / 11.15 tok/s tg** vs `Q4_K_M` **69.0 / 9.39**), 4K RSS (**2.10 GiB steady / 2.40 GiB peak**), GBNF grammar overhead (**8.2 tok/s**), and live serializer check (**153 tok**)
- [ ] **M1:** NDK build of `libveridroid_llama.so` (`arm64-v8a`), verify KV-prefix suffix prefill & <1s cancel on device
- [x] **M2:** Run 100-trial `:rebinding-test` before/after benchmark on SM-A528B Android 17 (**0% → 97.98% interception**)
- [ ] **M3:** QLoRA fine-tune on AndroidControl + DroidCall + scrubbed personal traces (<$30 GPU), imatrix GGUF export, parity check
- [ ] **M4 (v1.0):** Signed APK release, Hugging Face model cards/GGUFs, unedited Airplane Mode 10-task demo recording
- [ ] **v1.1 (Deferred):** Narrow user-confirmed exact-task replay using M2's replay-ready audit logs

---

## References & Credits

- **Action Rebinding Threat Model:** *Mind the Gap: Action Rebinding Attacks against Android GUI Agents* (`arXiv:2601.12349`)
- **Pre-Execution Verification:** *PUSV: Pre-Execution UI State Verification* (`arXiv:2604.18860`)
- **Hybrid Deeplink + GUI Agents:** *GUI-Hopper* (`arXiv:2609.30887`), *MAS-Bench* (`arXiv:2509.06477`), *DroidCall* (`arXiv:2412.00402`)
- **Training Data & Prior On-Device Agents:** *AndroidControl* (`arXiv:2406.03679`), *PokeClaw*, *OpenPhoneUse*, *AutoDroid-V2* (`arXiv:2412.18116`), *AgentRR* (`arXiv:2505.17716`)

---

## License

Licensed under the [Apache License 2.0](LICENSE).
