"""
Merges AndroidControl (~80%), DroidCall (oversampled 3x -> ~15-20%), and scrubbed
self-recorded traces (oversampled 3-5x) into a shuffled SFT JSONL + calibration prompt
file for llama-imatrix, while reporting token-budget statistics before renting a GPU.
"""

from __future__ import annotations

import argparse
import json
import random
from pathlib import Path
from typing import Any

from ml.serializer import scrub_pii_for_trace


def estimate_tokens(row: dict[str, Any]) -> int:
    # Conservative 3.6 chars/token heuristic for English + XML/JSON schemas
    total_chars = sum(len(m.get("content", "")) for m in row.get("messages", []))
    return max(1, int(total_chars / 3.6))


def load_jsonl(path: Path) -> list[dict[str, Any]]:
    rows = []
    with path.open("r", encoding="utf-8") as f:
        for line in f:
            if line.strip():
                rows.append(json.loads(line))
    return rows


def scrub_row(row: dict[str, Any]) -> dict[str, Any]:
    cleaned_msgs = []
    for m in row.get("messages", []):
        cleaned_msgs.append(
            {"role": m["role"], "content": scrub_pii_for_trace(m.get("content", ""))}
        )
    out = dict(row)
    out["messages"] = cleaned_msgs
    return out


def merge_splits(
    android_control_rows: list[dict[str, Any]],
    droidcall_rows: list[dict[str, Any]],
    self_rows: list[dict[str, Any]],
    droidcall_repeat: int = 3,
    self_repeat: int = 4,
    seed: int = 42,
) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    merged: list[dict[str, Any]] = []
    merged.extend(android_control_rows)
    for _ in range(droidcall_repeat):
        merged.extend(droidcall_rows)
    scrubbed_self = [scrub_row(r) for r in self_rows]
    for _ in range(self_repeat):
        merged.extend(scrubbed_self)

    rng = random.Random(seed)
    rng.shuffle(merged)

    token_counts = [estimate_tokens(r) for r in merged]
    total_tokens = sum(token_counts)
    avg_tokens = (total_tokens / len(merged)) if merged else 0.0
    p95_tokens = sorted(token_counts)[int(len(token_counts) * 0.95)] if token_counts else 0

    summary = {
        "total_rows": len(merged),
        "android_control_rows": len(android_control_rows),
        "droidcall_effective_rows": len(droidcall_rows) * droidcall_repeat,
        "self_effective_rows": len(scrubbed_self) * self_repeat,
        "estimated_total_tokens": total_tokens,
        "estimated_avg_tokens_per_row": round(avg_tokens, 1),
        "estimated_p95_tokens": p95_tokens,
        "estimated_4090_hours_at_4k_tok_s": round(total_tokens / 4000.0 / 3600.0, 2),
    }
    return merged, summary


def main() -> None:
    parser = argparse.ArgumentParser(description="Merge VeriDroid SFT datasets and build imatrix calibration prompts")
    parser.add_argument("--android-control", type=Path, required=True)
    parser.add_argument("--droidcall", type=Path, required=True)
    parser.add_argument("--self-traces", type=Path, default=None)
    parser.add_argument("--out-train", type=Path, required=True)
    parser.add_argument("--out-calib", type=Path, required=True)
    parser.add_argument("--calib-count", type=int, default=300)
    args = parser.parse_args()

    ac = load_jsonl(args.android_control)
    dc = load_jsonl(args.droidcall)
    st = load_jsonl(args.self_traces) if args.self_traces and args.self_traces.exists() else []

    merged, summary = merge_splits(ac, dc, st)
    with args.out_train.open("w", encoding="utf-8") as fout:
        for r in merged:
            fout.write(json.dumps(r, ensure_ascii=False) + "\n")

    with args.out_calib.open("w", encoding="utf-8") as fcal:
        for r in merged[: args.calib_count]:
            user_content = next((m["content"] for m in r["messages"] if m["role"] == "user"), "")
            fcal.write(user_content.replace("\n", " ") + "\n")

    print(json.dumps(summary, indent=2))


if __name__ == "__main__":
    main()
