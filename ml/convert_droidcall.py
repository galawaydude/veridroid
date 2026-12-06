"""
Converts `mllmTeam/DroidCall` JSONL rows into VeriDroid's unified single-line JSON schema.
Handles Python-style function calls (e.g. `set_alarm(hour=7, minute=30, label='Gym')`)
or JSON tool calls from DroidCall and maps them to our curated IntentCatalog.
"""

from __future__ import annotations

import argparse
import ast
import json
from pathlib import Path
from typing import Any, Optional

from ml.schema import STATIC_SYSTEM_PREFIX, compute_risk_tier, format_action_json, risk_label_for_tier

# Maps common DroidCall function names to VeriDroid IntentCatalog names
DROIDCALL_NAME_MAP = {
    "set_alarm": "set_alarm",
    "create_alarm": "set_alarm",
    "set_timer": "set_timer",
    "create_timer": "set_timer",
    "show_alarms": "show_alarms",
    "insert_calendar_event": "insert_calendar_event",
    "add_calendar_event": "insert_calendar_event",
    "send_sms": "sms_compose",
    "compose_sms": "sms_compose",
    "sms_compose": "sms_compose",
    "send_email": "email_compose",
    "compose_email": "email_compose",
    "email_compose": "email_compose",
    "dial": "dial_number",
    "dial_number": "dial_number",
    "call": "call_number",
    "call_number": "call_number",
    "add_contact": "add_contact",
    "insert_contact": "add_contact",
    "web_search": "web_search",
    "search_web": "web_search",
    "map_search": "map_search",
    "search_location": "map_search",
    "navigate": "map_navigate",
    "open_camera": "open_camera",
    "take_photo": "open_camera",
    "media_search": "media_search",
    "play_music": "media_search",
    "create_note": "create_note",
    "open_wifi_settings": "open_wifi_settings",
    "open_bluetooth_settings": "open_bluetooth_settings",
    "open_display_settings": "open_display_settings",
    "open_sound_settings": "open_sound_settings",
}


def parse_python_call(expr: str) -> Optional[tuple[str, dict[str, Any]]]:
    """Safely parses a single Python function call expression via AST (no eval)."""
    cleaned = expr.strip()
    if cleaned.startswith("```"):
        cleaned = "\n".join(
            line for line in cleaned.splitlines() if not line.strip().startswith("```")
        ).strip()
    try:
        tree = ast.parse(cleaned, mode="eval")
    except SyntaxError:
        return None
    if not isinstance(tree.body, ast.Call) or not isinstance(tree.body.func, ast.Name):
        return None
    fn_name = tree.body.func.id
    kwargs: dict[str, Any] = {}
    for kw in tree.body.keywords:
        if kw.arg is None:
            continue
        try:
            kwargs[kw.arg] = ast.literal_eval(kw.value)
        except ValueError:
            return None
    return fn_name, kwargs


def convert_droidcall_row(row: dict[str, Any]) -> Optional[dict[str, Any]]:
    messages = row.get("messages") or []
    user_text = next((m.get("content", "") for m in messages if m.get("role") == "user"), "")
    assistant_text = next(
        (m.get("content", "") for m in messages if m.get("role") == "assistant"), ""
    )
    if not user_text or not assistant_text:
        return None

    parsed = parse_python_call(assistant_text)
    if parsed is None:
        return None
    raw_fn, raw_args = parsed
    mapped_fn = DROIDCALL_NAME_MAP.get(raw_fn)
    if mapped_fn is None:
        return None

    tier = compute_risk_tier("intent", None, "", intent_fn=mapped_fn)
    target = format_action_json(
        thought=f"use {mapped_fn} intent directly",
        action="intent",
        params={"fn": mapped_fn, "args": raw_args},
        risk=risk_label_for_tier(tier),
    )

    user_prompt = (
        f"<task>{user_text.strip()}</task>\n"
        f"<plan>intent: {mapped_fn}</plan>\n"
        "<history>\n</history>\n"
        '<screen pkg=com.android.launcher3 win="Home" kb=hidden>\n</screen>'
    )
    return {
        "source": "droidcall",
        "messages": [
            {"role": "system", "content": STATIC_SYSTEM_PREFIX},
            {"role": "user", "content": user_prompt},
            {"role": "assistant", "content": target},
        ],
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Convert DroidCall JSONL to VeriDroid format")
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()

    kept = 0
    dropped = 0
    with args.input.open("r", encoding="utf-8") as fin, args.output.open("w", encoding="utf-8") as fout:
        for line in fin:
            if not line.strip():
                continue
            converted = convert_droidcall_row(json.loads(line))
            if converted is None:
                dropped += 1
            else:
                fout.write(json.dumps(converted, ensure_ascii=False) + "\n")
                kept += 1

    total = kept + dropped
    rate = (dropped / total * 100.0) if total else 0.0
    print(f"DroidCall conversion done: kept={kept}, dropped={dropped} ({rate:.1f}% drop rate)")


if __name__ == "__main__":
    main()
