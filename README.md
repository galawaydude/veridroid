# VeriDroid

An **offline Android phone agent**. One task-fine-tuned 2B–4B text model (GGUF via `llama.cpp`) runs locally on the handset with **no cloud API, no PC, and no ADB**. It invokes **Android Intents and deep links first** and falls back to **pruned accessibility-tree actions** for the last mile. Before every action it **re-verifies the live target node and foreground window** to mitigate Action Rebinding, and irreversible actions require a human gesture on an approval surface the agent cannot touch.

> **Sideload-only:** Google Play policy prohibits non-accessibility-tool apps from using `AccessibilityService` to autonomously plan and execute actions. VeriDroid declares `android:isAccessibilityTool="false"` and is distributed solely via GitHub Releases / source builds. It does not work under Android 17 Advanced Protection, cannot read screens that apps mark as `accessibilityDataSensitive` (e.g., banking/login views), and is slower and less capable than cloud frontier agents.

---

## Positioning & Prior Art

VeriDroid builds on ideas from prior work—none of its individual ingredients is claimed as a "first". Its contribution is the **evaluated on-device combination**: a fine-tuned 2B–4B GGUF intent+GUI text model on `llama.cpp`, paired with a measured mitigation for the **Action Rebinding** attack (`arXiv:2601.12349`) and an unreachable approval surface.

| Project | Where model runs | Model | Observation | Actions | Safety | Status |
|---|---|---|---|---|---|---|
| **PokeClaw** | On phone (LiteRT-LM) | Stock Gemma 4 E2B | A11y tree text + screenshot tool | GUI + `open_app` / `send_message` | Stuck detection; injection on roadmap | Active, Apache-2.0 |
| **GUI-Hopper** | Not stated (paper) | Fine-tuned Qwen3.5 4B–35B | Screenshots | Deeplink-first + GUI fallback | None | Paper only (`2609.30887`) |
| **DroidCall** | Research (2–3B) | Fine-tuned 2–3B SLMs | Query only | 24 Android Intents only | None | Dormant, MIT |
| **OpenPhoneUse** | Loop on phone, cloud LLM | Cloud LLMs | A11y + Set-of-Mark screenshot | GUI + deep links | Payment confirm; taint-and-confirm | Active, MIT |
| **AutoDroid-V2** | Phone (`llama.cpp`), UI via ADB | Fine-tuned Llama-3.1 8B | GUI tree text / XPath | Generated script per task | None | Research code |
| **VeriDroid (this repo)** | **On phone (`llama.cpp` GGUF)** | **Fine-tuned Qwen3.5 2B / 4B** | **Pruned A11y text (<700 tok)** | **Intent/deeplink-first + node-bound GUI** | **Pre-tap fingerprint + epoch check, dynamic GBNF grammar, 4-tier gate, unreachable approval overlay** | **Active, Apache-2.0** |

Credits & inspirations: PokeClaw (on-device agent UX), DroidCall (intent-calling dataset & schema), GUI-Hopper & MAS-Bench (deeplink+GUI hybrid gains on small models), AndroidControl (accessibility-tree training data), OpenPhoneUse (confirmation & tainting concepts), PUSV (`arXiv:2604.18860`, pre-execution verification), and Action Rebinding (`arXiv:2601.12349`, threat model).

---

## Architecture

```
+-----------------------------------------------------------------------+
|  :app (Android Kotlin, minSdk 33, compileSdk 36, isAccessibilityTool=false)
|  - AgentAccessibilityService (windows, windowEpoch, node-bound performAction)
|  - AgentForegroundService (specialUse FGS + thermal headroom throttling)
|  - OverlayController (TYPE_ACCESSIBILITY_OVERLAY HUD + hold-to-approve gate)
|  - IntentDispatcher (curated Intents & deep links + foreground verification)
+-----------------------------------+-----------------------------------+
                                    |
        +---------------------------+---------------------------+
        v                                                       v
+---------------------------------------+   +----------------------------------+
|  :core (Pure Kotlin JVM — 100% tested)|   |  :llama (Android NDK / JNI)      |
|  - TreePruner & ScreenSerializer      |   |  - Upstream llama.cpp (pinned)   |
|  - ActionParser & Unified Schema      |   |  - veridroid_llama.cpp:          |
|  - DynamicGbnfGenerator (per-screen)  |   |    * per-step GBNF sampler       |
|  - PreTapVerifier (Fingerprint/Epoch) |   |    * KV-prefix reuse             |
|  - RiskEngine (Tiers 0-3, rules>=LLM) |   |    * chunked cancellable prefill |
|  - PromptSanitizer & AuditLogger      |   |    * jlong handles (no globals)  |
+---------------------------------------+   +----------------------------------+
        ^
        | Shared Golden Fixtures (`spec/golden/`) — Zero Train/Serve Skew
        v
+---------------------------------------+   +----------------------------------+
|  ml/ (Python Training & Eval)         |   |  :rebinding-test (Attack Bench)  |
|  - serializer.py (byte-for-byte match)|   |  - Reproduces arXiv:2601.12349   |
|  - convert_android_control.py         |   |    foreground swap during local  |
|  - convert_droidcall.py               |   |    inference window (100 trials) |
|  - train_qlora.py (Unsloth Qwen3.5)   |   +----------------------------------+
|  - export_gguf.sh (imatrix Q4_0/Q4_K_M)|
|  - eval_parity.py (HF vs GGUF match)  |
+---------------------------------------+
```

---

## Quick Start (Laptop — No Phone Required)

Run the pure-JVM Kotlin test suite and Python cross-language golden-fixture parity tests (low RAM, `--no-daemon`):

```bash
# 1. Kotlin :core unit tests (serializer, GBNF, verifier, risk engine, state machine, golden parity)
./gradlew :core:test --no-daemon

# 2. Python ML pipeline & byte-for-byte golden fixture parity tests
python3 -m unittest discover -s ml/tests -v
```

### Full Android Build (when Android SDK + NDK are available)

1. Pin upstream `llama.cpp` as a submodule under `llama/src/main/cpp/llama.cpp`:
   ```bash
   git submodule add https://github.com/ggml-org/llama.cpp.git llama/src/main/cpp/llama.cpp
   git -C llama/src/main/cpp/llama.cpp checkout b13023   # verify tag before building
   ```
2. Build APKs (RAM-capped via `gradle.properties`):
   ```bash
   ./gradlew :app:assembleDebug :rebinding-test:assembleDebug --no-daemon
   ```
3. Run M0 on-device prefill/decode benchmark (`Q4_0` vs `Q4_K_M`, 2B vs 4B) before spending GPU budget:
   ```bash
   ./tools/bench_on_device.sh
   ```

---

## Security Model (Honest Boundaries)

- **Mitigates, does not eliminate TOCTOU:** Pre-tap verification narrows the Action Rebinding window from seconds (local inference) to milliseconds and binds actions to live component handles (`AccessibilityNodeInfo.performAction`), rather than screen pixels.
- **Assumes the 2B–4B model is injectable:** Protection comes from deterministic code around the model:
  1. Per-step **GBNF grammar** (closed action vocabulary, per-role element IDs, task package allow-list, bounded string lengths).
  2. **Deterministic 4-tier Risk Engine** on the live refreshed node (the model's `risk` field can only *raise* the tier, never lower it).
  3. **Task-scoped package allow-list** and pre-observation `<plan>`.
  4. **Unreachable approval overlay** (`TYPE_ACCESSIBILITY_OVERLAY` excluded from observation, `AWAITING_APPROVAL` state blocks model output, `filterTouchesWhenObscured`, hold-to-approve / `BiometricPrompt`, full re-verification after human tap).
  5. **Tier 3 never automated:** passwords, OTPs, biometrics, **permission grants**, accessibility settings, device admin, package installer, payment auth always return control to the user.

---

## Roadmap

- **M0:** Skeleton, serializer golden tests, on-phone prefill/decode numbers (`Q4_0` vs `Q4_K_M`).
- **M1:** Embedded `:llama` JNI (GBNF, KV-prefix reuse, <1s cancel, `specialUse` FGS).
- **M2:** Hybrid Intent+GUI executor, pre-tap verifier, 4-tier safety overlay, 100-trial Rebinding benchmark.
- **M3:** AndroidControl + DroidCall + self-recorded QLoRA fine-tune (<$30 GPU), imatrix GGUF export & parity eval.
- **M4:** Signed APK release, Hugging Face weights/model cards, unedited Airplane Mode demo.
- **v1.1 (deferred):** Narrow, user-confirmed exact-task replay using M2's replay-ready audit log.
