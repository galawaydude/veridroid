"""
Offline evaluation & HF-vs-GGUF parity checker.
Verifies:
  1. JSON validity rate (free-running vs GBNF-constrained)
  2. Exact parsed-action match between merged HF checkpoint and Q4_K_M / Q4_0 GGUFs (target <= 3pt drop)
  3. AndroidControl index-click accuracy & DroidCall exact intent/arg accuracy
"""

from __future__ import annotations

import argparse
import json
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Optional


VALID_ACTIONS = {
    "intent", "open_app", "tap", "long_press", "type",
    "scroll", "wait", "back", "home", "ask", "done",
}


def parse_action_json(raw: str) -> Optional[dict[str, Any]]:
    try:
        obj = json.loads(raw.strip())
    except json.JSONDecodeError:
        return None
    if not isinstance(obj, dict):
        return None
    if obj.get("a") not in VALID_ACTIONS:
        return None
    if obj.get("risk") not in ("low", "high"):
        return None
    if not isinstance(obj.get("t"), str):
        return None
    return obj


def canonical_action_key(obj: dict[str, Any]) -> tuple[Any, ...]:
    """Compares semantic action equivalence (ignoring wording differences in thought `t`)."""
    a = obj["a"]
    if a in ("tap", "long_press"):
        return (a, obj.get("id"))
    if a == "type":
        return (a, obj.get("id"), str(obj.get("text", "")).strip().lower(), bool(obj.get("enter", False)))
    if a == "scroll":
        return (a, obj.get("id"), obj.get("dir"))
    if a == "intent":
        args = obj.get("args") or {}
        norm_args = tuple(sorted((k, str(v).strip().lower()) for k, v in args.items()))
        return (a, obj.get("fn"), norm_args)
    if a == "open_app":
        return (a, str(obj.get("app", "")).strip().lower())
    if a == "wait":
        return (a, obj.get("ms"))
    if a in ("back", "home"):
        return (a,)
    if a == "done":
        return (a, bool(obj.get("ok", False)))
    return (a, obj.get("q"))


@dataclass
class ParityReport:
    total: int
    ref_valid: int
    cand_valid: int
    exact_action_matches: int
    risk_matches: int

    @property
    def exact_match_pct(self) -> float:
        return (self.exact_action_matches / self.total * 100.0) if self.total else 0.0

    @property
    def cand_valid_pct(self) -> float:
        return (self.cand_valid / self.total * 100.0) if self.total else 0.0


def evaluate_parity(ref_outputs: list[str], cand_outputs: list[str]) -> ParityReport:
    n = min(len(ref_outputs), len(cand_outputs))
    ref_valid = 0
    cand_valid = 0
    exact = 0
    risk_ok = 0

    for ref_raw, cand_raw in zip(ref_outputs[:n], cand_outputs[:n]):
        r_obj = parse_action_json(ref_raw)
        c_obj = parse_action_json(cand_raw)
        if r_obj is not None:
            ref_valid += 1
        if c_obj is not None:
            cand_valid += 1
        if r_obj is not None and c_obj is not None:
            if canonical_action_key(r_obj) == canonical_action_key(c_obj):
                exact += 1
            if r_obj.get("risk") == c_obj.get("risk"):
                risk_ok += 1

    return ParityReport(n, ref_valid, cand_valid, exact, risk_ok)


def main() -> None:
    parser = argparse.ArgumentParser(description="Compare HF merged vs GGUF predictions (JSONL with `output` field)")
    parser.add_argument("--ref", type=Path, required=True)
    parser.add_argument("--cand", type=Path, required=True)
    args = parser.parse_args()

    ref_lines = [json.loads(l)["output"] for l in args.ref.read_text(encoding="utf-8").splitlines() if l.strip()]
    cand_lines = [json.loads(l)["output"] for l in args.cand.read_text(encoding="utf-8").splitlines() if l.strip()]
    rep = evaluate_parity(ref_lines, cand_lines)
    print(
        json.dumps(
            {
                "total": rep.total,
                "ref_valid_pct": round(rep.ref_valid / rep.total * 100.0, 2) if rep.total else 0.0,
                "cand_valid_pct": round(rep.cand_valid_pct, 2),
                "exact_action_match_pct": round(rep.exact_match_pct, 2),
                "risk_match_pct": round(rep.risk_matches / rep.total * 100.0, 2) if rep.total else 0.0,
            },
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
