"""
Exact Python implementation of VeriDroid's 7-step pruning & flat indexed serializer.
Must match `core/src/main/kotlin/dev/veridroid/core/ScreenSerializer.kt` byte-for-byte
against all fixtures in `spec/golden/`.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Any, Optional

MAX_LABEL_LEN = 50
REDACTED_PASSWORD = "[REDACTED]"

CONTROL_TOKENS = (
    "<|im_start|>",
    "<|im_end|>",
    "<|endoftext|>",
    "<|system|>",
    "<|user|>",
    "<|assistant|>",
    "<think>",
    "</think>",
    "<screen",
    "</screen>",
    "<task",
    "</task>",
    "<plan",
    "</plan>",
    "<history",
    "</history>",
)

_WHITESPACE_RE = re.compile(r"\s+")
_EMAIL_RE = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}")
_PHONE_RE = re.compile(r"(?:\+?\d{1,3}[\s.-]?)?(?:\(?\d{3}\)?[\s.-]?)\d{3}[\s.-]?\d{4}")
_CARD_RE = re.compile(r"\b(?:\d[ -]*?){13,19}\b")


def sanitize_label(raw: Optional[str], max_len: int = MAX_LABEL_LEN) -> str:
    if not raw or not raw.strip():
        return ""
    s = raw
    for tok in CONTROL_TOKENS:
        s = re.sub(re.escape(tok), " ", s, flags=re.IGNORECASE)
    s = s.replace('"', "'")
    s = _WHITESPACE_RE.sub(" ", s).strip()
    if len(s) > max_len:
        s = s[:max_len].rstrip() + "..."
    return s


def stable_label_hash(text: Optional[str], content_description: Optional[str]) -> int:
    """Deterministic FNV-1a 32-bit signed hash matching Kotlin PromptSanitizer.stableLabelHash."""
    parts = []
    for item in (text, content_description):
        if item is not None:
            cleaned = sanitize_label(item, max_len=120)
            if cleaned:
                parts.append(cleaned)
    norm = " ".join(parts).lower()
    h = 0x811C9DC5
    for b in norm.encode("utf-8"):
        h ^= b
        h = (h * 0x01000193) & 0xFFFFFFFF
    if h >= 0x80000000:
        h -= 0x100000000
    return h


def scrub_pii_for_trace(raw: str) -> str:
    s = _EMAIL_RE.sub("<EMAIL>", raw)
    s = _CARD_RE.sub("<CARD>", s)
    s = _PHONE_RE.sub("<PHONE>", s)
    return s


def extract_resource_id_tail(resource_id: Optional[str]) -> Optional[str]:
    if not resource_id or not resource_id.strip():
        return None
    idx = resource_id.rfind("/")
    if idx >= 0 and idx + 1 < len(resource_id):
        return resource_id[idx + 1 :]
    return resource_id


@dataclass(frozen=True)
class RectBox:
    left: int
    top: int
    right: int
    bottom: int

    @property
    def width(self) -> int:
        return self.right - self.left

    @property
    def height(self) -> int:
        return self.bottom - self.top

    @property
    def area(self) -> int:
        return max(0, self.width) * max(0, self.height)

    def is_valid(self) -> bool:
        return self.width > 0 and self.height > 0

    def intersects(self, other: RectBox) -> bool:
        return (
            self.left < other.right
            and self.right > other.left
            and self.top < other.bottom
            and self.bottom > other.top
        )

    def contains_point(self, x: int, y: int) -> bool:
        return self.left <= x <= self.right and self.top <= y <= self.bottom


@dataclass
class SerializedElement:
    id: int
    role: str
    label: str
    hint: Optional[str]
    resource_id_tail: Optional[str]
    clickable: bool
    long_clickable: bool
    editable: bool
    checkable: bool
    checked: bool
    focused: bool
    enabled: bool
    scrollable: bool
    scroll_dir: Optional[str]
    password: bool
    sensitive: bool
    untrusted: bool
    list_row_summary: Optional[str]
    bounds: RectBox
    path: list[tuple[str, int]] = field(default_factory=list)


@dataclass
class SerializedScreen:
    package_name: str
    window_title: str
    window_id: int
    keyboard_shown: bool
    elements: list[SerializedElement]
    rendered: str

    @property
    def clickable_ids(self) -> list[int]:
        return [e.id for e in self.elements if e.clickable or e.long_clickable]

    @property
    def editable_ids(self) -> list[int]:
        return [e.id for e in self.elements if e.editable]

    @property
    def scrollable_ids(self) -> list[int]:
        return [e.id for e in self.elements if e.scrollable]


class ScreenSerializer:
    def __init__(
        self,
        agent_package_prefix: str = "dev.veridroid.app",
        max_elements: int = 40,
        max_list_items: int = 12,
        max_webview_items: int = 15,
    ) -> None:
        self.agent_package_prefix = agent_package_prefix
        self.max_elements = max_elements
        self.max_list_items = max_list_items
        self.max_webview_items = max_webview_items

    def serialize(self, window: dict[str, Any]) -> SerializedScreen:
        pkg = window.get("packageName", "")
        win_title = sanitize_label(window.get("windowTitle", ""), max_len=40)
        kb_shown = bool(window.get("keyboardShown", False))
        kb_state = "shown" if kb_shown else "hidden"
        win_type = window.get("windowType", "APPLICATION")
        win_id = int(window.get("windowId", 0))

        if (
            pkg.startswith(self.agent_package_prefix)
            or win_type in ("ACCESSIBILITY_OVERLAY", "INPUT_METHOD")
        ):
            rendered = f'<screen pkg={pkg} win="{win_title}" kb={kb_state}>\n</screen>'
            return SerializedScreen(pkg, win_title, win_id, kb_shown, [], rendered)

        screen_rect = RectBox(
            0,
            0,
            int(window.get("screenWidth", 1080)),
            int(window.get("screenHeight", 2400)),
        )
        elements: list[SerializedElement] = []
        root = window.get("root")
        if root is not None:
            self._traverse(
                node=root,
                screen_rect=screen_rect,
                path=[(root.get("className", ""), 0)],
                in_webview=False,
                webview_counter=[0],
                list_item_remaining=None,
                out=elements,
            )

        lines = [f'<screen pkg={pkg} win="{win_title}" kb={kb_state}>']
        for el in elements:
            lines.append(self._format_element_line(el))
        lines.append("</screen>")

        return SerializedScreen(
            package_name=pkg,
            window_title=win_title,
            window_id=win_id,
            keyboard_shown=kb_shown,
            elements=elements,
            rendered="\n".join(lines),
        )

    def _traverse(
        self,
        node: dict[str, Any],
        screen_rect: RectBox,
        path: list[tuple[str, int]],
        in_webview: bool,
        webview_counter: list[int],
        list_item_remaining: Optional[list[int]],
        out: list[SerializedElement],
    ) -> None:
        if len(out) >= self.max_elements:
            return
        if not node.get("visibleToUser", True):
            return

        cls = node.get("className", "")
        is_web_root = "webview" in cls.lower()
        now_in_webview = in_webview or is_web_root

        b = node.get("bounds") or [0, 0, 0, 0]
        bounds = RectBox(int(b[0]), int(b[1]), int(b[2]), int(b[3]))
        on_screen = bounds.is_valid() and bounds.intersects(screen_rect)

        clickable = bool(node.get("clickable", False))
        long_clickable = bool(node.get("longClickable", False))
        editable = bool(node.get("editable", False))
        checkable = bool(node.get("checkable", False))
        scrollable = bool(node.get("scrollable", False))
        interactive = clickable or long_clickable or editable or checkable or scrollable

        direct_label = self._extract_direct_label(node)
        folded_ids: set[int] = set()

        if (clickable or long_clickable) and not direct_label and not scrollable and not editable:
            collected: list[tuple[dict[str, Any], str]] = []
            self._collect_foldable_leaves(node, screen_rect, collected)
            if collected:
                folded = " · ".join(lbl for _, lbl in collected[:3])
                direct_label = sanitize_label(folded)
                folded_ids = {id(n) for n, _ in collected}

        role = self._classify_role(node)
        children = node.get("children") or []
        is_leaf_with_text = len(children) == 0 and bool(direct_label)
        should_emit = on_screen and not is_web_root and (interactive or is_leaf_with_text)

        child_list_quota = list_item_remaining

        if should_emit:
            allow_by_quota = True
            if now_in_webview and webview_counter[0] >= self.max_webview_items:
                allow_by_quota = False
            elif list_item_remaining is not None and not scrollable and list_item_remaining[0] <= 0:
                allow_by_quota = False

            if allow_by_quota:
                list_summary = self._build_list_row_summary(node) if role == "list" else None
                scroll_dir = self._compute_scroll_dir(node)
                hint_raw = sanitize_label(node.get("hintText"), max_len=40) if editable else ""
                hint = hint_raw or None

                el = SerializedElement(
                    id=len(out) + 1,
                    role=role,
                    label=direct_label,
                    hint=hint,
                    resource_id_tail=extract_resource_id_tail(node.get("resourceId")),
                    clickable=clickable,
                    long_clickable=long_clickable,
                    editable=editable,
                    checkable=checkable,
                    checked=bool(node.get("checked", False)),
                    focused=bool(node.get("focused", False)),
                    enabled=bool(node.get("enabled", True)),
                    scrollable=scrollable,
                    scroll_dir=scroll_dir,
                    password=bool(node.get("password", False)),
                    sensitive=bool(node.get("accessibilityDataSensitive", False)),
                    untrusted=now_in_webview,
                    list_row_summary=list_summary,
                    bounds=bounds,
                    path=list(path),
                )
                out.append(el)

                if now_in_webview:
                    webview_counter[0] += 1
                if role == "list":
                    child_list_quota = [self.max_list_items]
                elif list_item_remaining is not None:
                    list_item_remaining[0] -= 1

        for idx, child in enumerate(children):
            if len(out) >= self.max_elements:
                break
            if id(child) in folded_ids:
                continue
            self._traverse(
                node=child,
                screen_rect=screen_rect,
                path=path + [(child.get("className", ""), idx)],
                in_webview=now_in_webview,
                webview_counter=webview_counter,
                list_item_remaining=child_list_quota,
                out=out,
            )

    def _extract_direct_label(self, node: dict[str, Any]) -> str:
        if node.get("password", False):
            return REDACTED_PASSWORD
        text = node.get("text")
        raw = text if (text and str(text).strip()) else node.get("contentDescription")
        return sanitize_label(raw)

    def _collect_foldable_leaves(
        self,
        parent: dict[str, Any],
        screen_rect: RectBox,
        out: list[tuple[dict[str, Any], str]],
    ) -> None:
        for child in parent.get("children") or []:
            if not child.get("visibleToUser", True):
                continue
            interactive = any(
                bool(child.get(k, False))
                for k in ("clickable", "longClickable", "editable", "checkable", "scrollable")
            )
            if interactive:
                continue
            grandkids = child.get("children") or []
            if not grandkids:
                b = child.get("bounds") or [0, 0, 0, 0]
                box = RectBox(int(b[0]), int(b[1]), int(b[2]), int(b[3]))
                if box.is_valid() and box.intersects(screen_rect):
                    lbl = self._extract_direct_label(child)
                    if lbl:
                        out.append((child, lbl))
            else:
                self._collect_foldable_leaves(child, screen_rect, out)

    def _build_list_row_summary(self, list_node: dict[str, Any]) -> Optional[str]:
        total = list_node.get("collectionRowCount")
        if total is None:
            return None
        indices: list[int] = []

        def walk(n: dict[str, Any]) -> None:
            if not n.get("visibleToUser", True):
                return
            r = n.get("collectionItemRowIndex")
            if r is not None:
                indices.append(int(r))
            for c in n.get("children") or []:
                walk(c)

        walk(list_node)
        if not indices:
            return None
        return f"rows {min(indices)}-{max(indices)} of {int(total)}"

    def _compute_scroll_dir(self, node: dict[str, Any]) -> Optional[str]:
        if not node.get("scrollable", False):
            return None
        up = bool(node.get("scrollUp", False))
        down = bool(node.get("scrollDown", False))
        if up and down:
            return "both"
        if up:
            return "up"
        return "down"

    def _classify_role(self, node: dict[str, Any]) -> str:
        cls = node.get("className", "")
        if node.get("editable", False) or "EditText" in cls or "AutoCompleteTextView" in cls:
            return "edit"
        if "Switch" in cls or "ToggleButton" in cls:
            return "switch"
        if (
            node.get("checkable", False)
            or "CheckBox" in cls
            or "RadioButton" in cls
            or "CheckedTextView" in cls
        ):
            return "check"
        if "Tab" in cls:
            return "tab"
        if node.get("scrollable", False) and any(
            k in cls for k in ("RecyclerView", "ListView", "GridView", "ScrollView")
        ):
            return "list"
        if "WebView" in cls:
            return "web"
        if (
            node.get("clickable", False)
            or node.get("longClickable", False)
            or "Button" in cls
            or "ImageButton" in cls
        ):
            return "btn"
        if "ImageView" in cls:
            return "img"
        return "text"

    def _format_element_line(self, el: SerializedElement) -> str:
        parts = [str(el.id), el.role]
        if el.label:
            parts.append(f'"{el.label}"')
        if el.hint:
            parts.append(f'hint="{el.hint}"')
        if el.list_row_summary:
            parts.append(el.list_row_summary)
        if el.focused:
            parts.append("focused")
        if el.checked:
            parts.append("checked")
        if not el.enabled:
            parts.append("disabled")
        if el.password:
            parts.append("password")
        if el.sensitive:
            parts.append("sensitive")
        if el.scroll_dir:
            parts.append(f"scroll={el.scroll_dir}")
        if el.untrusted:
            parts.append("untrusted")
        return " ".join(parts)
