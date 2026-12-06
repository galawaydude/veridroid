# VeriDroid Observation & Schema Specification (v1)

This specification is the **single source of truth** shared between:
- Kotlin `:core` (`dev.veridroid.core.ScreenSerializer`, `DynamicGbnfGenerator`, `RiskEngine`, `ActionParser`)
- Python `ml/` (`ml/serializer.py`, `ml/schema.py`, `ml/convert_android_control.py`)

Both implementations MUST pass identical golden tests in `spec/golden/` to guarantee **zero train/serve skew**.

---

## 1. Seven-Step Pruning & Serialization Pipeline

Given a `RawWindowSnapshot` (package name, window title, keyboard state, screen width/height, and root `RawUiNode` tree):

1. **Window filtering:** Skip any window belonging to the agent's own package (`dev.veridroid.app*`), any `TYPE_ACCESSIBILITY_OVERLAY`, and by default any IME (`TYPE_INPUT_METHOD`) window.
2. **Visibility & geometry drop:** Drop any node where `visibleToUser == false`, `width <= 0 || height <= 0`, or whose bounding box does not intersect the screen rect `[0, 0, screenW, screenH]`. (Note: container nodes with visible descendants are still traversed; only the node itself is dropped as an emitted item if offscreen/invisible—unless `visibleToUser == false`, which prunes the whole invisible subtree.)
3. **Label normalization & sanitization:**
   - Trim whitespace and collapse internal runs of whitespace/newlines into single spaces.
   - Strip chat-template control tokens (`<|im_start|>`, `<|im_end|>`, `<|endoftext|>`, `<think>`, `</think>`) and XML observation delimiters (`<screen`, `</screen>`, `<task`, `</task>`, `<plan`, `</plan>`, `<history`, `</history>`).
   - Escape `"` as `'` inside quoted screen labels so every line parses unambiguously.
   - Truncate label text to **50 characters** (append `...` if truncated, total max 53 chars).
   - Password fields (`isPassword == true`): replace text content with `[REDACTED]`.
4. **Label folding onto clickable ancestors:**
   - If a node is `clickable || longClickable` and has no direct text/contentDescription, fold concatenated text from its non-interactive descendant leaves (up to 3 leaves, joined by `" · "`, truncated to 50 chars) as that clickable ancestor's label, and suppress those folded leaves from being emitted separately.
5. **Keep predicate & wrapper collapse:**
   - Keep a node if it is `clickable`, `longClickable`, `editable`, `checkable`, `scrollable`, or a non-folded leaf with non-empty normalized text or contentDescription.
   - Single-child non-interactive wrapper containers are collapsed automatically because only kept nodes are emitted.
   - **Homogeneous list cap:** Inside a `scrollable` list/RecyclerView container, emit at most **12** visible item entries plus one list summary line (e.g., `list rows 31-38 of 41 scroll=up` using `CollectionInfo`/`CollectionItemInfo`, degrading to `list scroll=down` when counts are absent).
   - **WebView subtree cap:** Inside a `WebView`, keep only interactive nodes and headings/short text, capped at **15** elements, and tag emitted lines with `untrusted`.
   - **Global element cap:** Hard cap at `maxElements` (default **40** for 4K context, **65** for 8K context).
6. **Role mapping (closed set):**
   - `edit` (`editable == true` or class contains `EditText` / `AutoCompleteTextView`)
   - `switch` (class contains `Switch` or `ToggleButton`)
   - `check` (`checkable == true` or class contains `CheckBox` / `RadioButton` / `CheckedTextView`)
   - `tab` (class contains `Tab` or role is Tab)
   - `list` (`scrollable == true` and class contains `RecyclerView` / `ListView` / `GridView` / `ScrollView` / `HorizontalScrollView`)
   - `web` (class contains `WebView`)
   - `btn` (`clickable || longClickable` or class contains `Button` / `ImageButton` / `FloatingActionButton`)
   - `img` (class contains `ImageView` and non-clickable with contentDescription)
   - `text` (fallback for static readable text leaves)
7. **Dense 1..N emission format:**
   - Header: `<screen pkg={pkg} win="{sanitizedWin}" kb={shown|hidden}>`
   - Each kept node `i` (1-indexed):
     `{i} {role}[ "{label}"][ hint="{hint}"][ rows {start}-{end} of {total}][ {states...}]`
   - State suffixes in canonical order: `focused`, `checked`, `disabled`, `password`, `sensitive`, `scroll=up|down|both`, `untrusted`.
   - Footer: `</screen>`
   - **No raw pixel bounds, no package prefixes on resource IDs.**

---

## 2. Unified Single-Line Action JSON Schema

Fixed key order: `t` (thought, ≤120 chars), `a` (closed action), action params, `risk` (`low` | `high`).

- `{"t":"...","a":"intent","fn":"<catalog_fn>","args":{...},"risk":"low|high"}`
- `{"t":"...","a":"open_app","app":"<allowlisted_app>","risk":"low"}`
- `{"t":"...","a":"tap","id":<clickid>,"risk":"low|high"}`
- `{"t":"...","a":"long_press","id":<clickid>,"risk":"low|high"}`
- `{"t":"...","a":"type","id":<editid>,"text":"...","enter":true|false,"risk":"low|high"}`
- `{"t":"...","a":"scroll","id":<scrollid>,"dir":"up|down","risk":"low"}`
- `{"t":"...","a":"wait","ms":500|1000|2000,"risk":"low"}`
- `{"t":"...","a":"back","risk":"low"}`
- `{"t":"...","a":"home","risk":"low"}`
- `{"t":"...","a":"ask","q":"...","risk":"low"}`
- `{"t":"...","a":"done","ok":true|false,"msg":"...","risk":"low"}`
