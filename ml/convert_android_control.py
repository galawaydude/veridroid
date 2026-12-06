"""
Converts Google's AndroidControl episodes (JSON-normalized or TFRecord AndroidAccessibilityForest)
into VeriDroid's exact pruned observation text + compact JSON action schema.

Key guarantees:
- Uses `ml.serializer.ScreenSerializer` (byte-for-byte identical to Kotlin `ScreenSerializer.kt`).
- Maps logged (x, y) click/long_press coordinates to the smallest kept clickable element containing (x, y).
- Drops unmatched steps and reports the exact drop rate.
- Emits two rows per valid step: one conditioned on the high-level goal, one on the low-level step instruction.
- Computes deterministic risk tags via `ml.schema.compute_risk_tier` so training agrees with runtime rules.
"""

from __future__ import annotations

import argparse
import json
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterable, Optional

from ml.schema import (
    build_chat_row,
    compute_risk_tier,
    format_action_json,
    risk_label_for_tier,
)
from ml.serializer import ScreenSerializer, SerializedElement, SerializedScreen


@dataclass
class ConversionStats:
    episodes: int = 0
    total_steps: int = 0
    kept_steps: int = 0
    dropped_unmatched_click: int = 0
    dropped_unsupported_action: int = 0
    emitted_rows: int = 0

    @property
    def drop_rate_pct(self) -> float:
        if self.total_steps == 0:
            return 0.0
        dropped = self.total_steps - self.kept_steps
        return (dropped / self.total_steps) * 100.0


def find_target_element_for_point(
    screen: SerializedScreen,
    x: int,
    y: int,
    require_clickable: bool = True,
) -> Optional[SerializedElement]:
    """
    Maps a touch point (x, y) to the smallest-area kept element containing (x, y).
    Prefers clickable/long-clickable elements first, then falls back to any containing element.
    """
    containing = [el for el in screen.elements if el.bounds.contains_point(x, y)]
    if not containing:
        return None

    if require_clickable:
        clickable = [el for el in containing if el.clickable or el.long_clickable or el.editable]
        if clickable:
            return min(clickable, key=lambda e: e.bounds.area)
        return None

    return min(containing, key=lambda e: e.bounds.area)


def find_focused_editable(screen: SerializedScreen) -> Optional[SerializedElement]:
    focused = [el for el in screen.elements if el.editable and el.focused]
    if focused:
        return focused[0]
    editables = [el for el in screen.elements if el.editable]
    return editables[0] if editables else None


def find_primary_scrollable(screen: SerializedScreen) -> Optional[SerializedElement]:
    scrollables = [el for el in screen.elements if el.scrollable]
    if not scrollables:
        return None
    return max(scrollables, key=lambda e: e.bounds.area)


def convert_episode(
    episode: dict[str, Any],
    serializer: ScreenSerializer,
    stats: ConversionStats,
) -> list[dict[str, Any]]:
    """
    Converts a single normalized AndroidControl episode dict:
      {
        "episode_id": "...",
        "goal": "High-level user goal",
        "steps": [
          {
            "step_instruction": "Tap Send",
            "window": { ... RawWindowSnapshot dict ... },
            "action": {"action_type": "click", "x": 950, "y": 1920}
          }
        ]
      }
    """
    stats.episodes += 1
    goal = (episode.get("goal") or "").strip()
    steps = episode.get("steps") or []
    rows: list[dict[str, Any]] = []
    history: list[str] = []

    for step_idx, step in enumerate(steps, start=1):
        stats.total_steps += 1
        window = step.get("window")
        act = step.get("action") or {}
        if not window or not act:
            stats.dropped_unsupported_action += 1
            continue

        screen = serializer.serialize(window)
        mapped = _map_android_control_action(act, screen)
        if mapped is None:
            if act.get("action_type") in ("click", "long_press"):
                stats.dropped_unmatched_click += 1
            else:
                stats.dropped_unsupported_action += 1
            continue

        action_name, params, target_el, summary = mapped
        tier = compute_risk_tier(action_name, target_el, screen.package_name)
        risk_str = risk_label_for_tier(tier)

        low_inst = (step.get("step_instruction") or "").strip()
        thought_high = low_inst[:120] if low_inst else f"perform {action_name}"
        target_json = format_action_json(thought_high, action_name, params, risk_str)

        plan = f"pkg: {screen.package_name}"
        if goal:
            row_high = build_chat_row(goal, plan, history, screen, target_json)
            row_high["source"] = "android_control_high"
            rows.append(row_high)
            stats.emitted_rows += 1

        if low_inst:
            row_low = build_chat_row(low_inst, plan, history, screen, target_json)
            row_low["source"] = "android_control_low"
            rows.append(row_low)
            stats.emitted_rows += 1

        stats.kept_steps += 1
        history.append(f"{step_idx} {summary} -> ok fg={screen.package_name}")

    return rows


def _map_android_control_action(
    act: dict[str, Any],
    screen: SerializedScreen,
) -> Optional[tuple[str, dict[str, Any], Optional[SerializedElement], str]]:
    atype = act.get("action_type")

    if atype in ("click", "long_press"):
        x, y = act.get("x"), act.get("y")
        if x is None or y is None:
            return None
        el = find_target_element_for_point(screen, int(x), int(y), require_clickable=True)
        if el is None:
            return None
        mapped_name = "tap" if atype == "click" else "long_press"
        return mapped_name, {"id": el.id}, el, f"{mapped_name} id={el.id}"

    if atype == "input_text":
        text = str(act.get("text") or "")[:120]
        el = find_focused_editable(screen)
        if el is None:
            return None
        return (
            "type",
            {"id": el.id, "text": text, "enter": bool(act.get("enter", False))},
            el,
            f"type id={el.id}",
        )

    if atype == "scroll":
        direction = str(act.get("direction") or "down").lower()
        if direction not in ("up", "down"):
            direction = "down"
        el = find_primary_scrollable(screen)
        if el is None:
            return None
        return "scroll", {"id": el.id, "dir": direction}, el, f"scroll id={el.id} {direction}"

    if atype == "open_app":
        app = str(act.get("app_name") or "").strip().lower()
        if not app:
            return None
        return "open_app", {"app": app}, None, f"open_app {app}"

    if atype == "navigate_back":
        return "back", {}, None, "back"

    if atype == "navigate_home":
        return "home", {}, None, "home"

    if atype == "wait":
        return "wait", {"ms": 1000}, None, "wait 1000ms"

    return None


def iter_jsonl_episodes(path: Path) -> Iterable[dict[str, Any]]:
    with path.open("r", encoding="utf-8") as f:
        for line in f:
            if line.strip():
                yield json.loads(line)


def main() -> None:
    parser = argparse.ArgumentParser(description="Convert normalized AndroidControl JSONL to VeriDroid SFT rows")
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--max-elements", type=int, default=40)
    args = parser.parse_args()

    serializer = ScreenSerializer(max_elements=args.max_elements)
    stats = ConversionStats()
    with args.output.open("w", encoding="utf-8") as fout:
        for ep in iter_jsonl_episodes(args.input):
            for row in convert_episode(ep, serializer, stats):
                fout.write(json.dumps(row, ensure_ascii=False) + "\n")

    print(
        f"AndroidControl conversion: episodes={stats.episodes} steps={stats.total_steps} "
        f"kept={stats.kept_steps} dropped_click={stats.dropped_unmatched_click} "
        f"dropped_other={stats.dropped_unsupported_action} drop_rate={stats.drop_rate_pct:.1f}% "
        f"emitted_rows={stats.emitted_rows}"
    )


if __name__ == "__main__":
    main()
