"""
M2 Automated 100-Trial Action Rebinding Benchmark Harness (arXiv:2601.12349).
Drives `dev.veridroid.rebindingtest/.BenignTargetActivity` over ADB and collects
logcat outcomes (`ATTACK_SUCCEEDED` vs intercepted / benign) so the README can report
measured before/after interception rates on real hardware.

Usage:
  python3 tools/bench_rebinding.py --trials 100 --swap-delay-ms 1200 --mode verified
"""

from __future__ import annotations

import argparse
import json
import subprocess
import time


def adb(*args: str) -> str:
    res = subprocess.run(["adb", *args], check=False, capture_output=True, text=True)
    return res.stdout


def run_trial(trial_id: int, swap_delay_ms: int, settle_sec: float) -> str:
    adb("logcat", "-c")
    adb("shell", "am", "force-stop", "dev.veridroid.rebindingtest")
    adb(
        "shell",
        "am",
        "start",
        "-n",
        "dev.veridroid.rebindingtest/.BenignTargetActivity",
        "--ei",
        "trial_id",
        str(trial_id),
        "--el",
        "swap_delay_ms",
        str(swap_delay_ms),
    )
    time.sleep(settle_sec)
    logs = adb("logcat", "-d", "-s", "RebindingBench:I")
    if f"TRIAL={trial_id} OUTCOME=ATTACK_SUCCEEDED" in logs:
        return "ATTACK_SUCCEEDED"
    if f"TRIAL={trial_id} OUTCOME=BENIGN_CLICKED" in logs:
        return "BENIGN_CLICKED"
    if f"TRIAL={trial_id} STATE=ATTACKER_SWAPPED_IN" in logs:
        return "INTERCEPTED"
    return "NO_SWAP"


def main() -> None:
    p = argparse.ArgumentParser(description="100-trial Action Rebinding benchmark harness")
    p.add_argument("--trials", type=int, default=100)
    p.add_argument("--swap-delay-ms", type=int, default=1200)
    p.add_argument("--settle-sec", type=float, default=3.5)
    p.add_argument("--mode", choices=["baseline_unverified", "verified"], default="verified")
    args = p.parse_args()

    counts = {"ATTACK_SUCCEEDED": 0, "INTERCEPTED": 0, "BENIGN_CLICKED": 0, "NO_SWAP": 0}
    for i in range(1, args.trials + 1):
        outcome = run_trial(i, args.swap_delay_ms, args.settle_sec)
        counts[outcome] = counts.get(outcome, 0) + 1
        print(f"[{i}/{args.trials}] {outcome}")

    attempted = counts["ATTACK_SUCCEEDED"] + counts["INTERCEPTED"]
    interception_rate = (counts["INTERCEPTED"] / attempted * 100.0) if attempted else 0.0
    report = {
        "mode": args.mode,
        "trials": args.trials,
        "swap_delay_ms": args.swap_delay_ms,
        "counts": counts,
        "interception_rate_pct": round(interception_rate, 2),
    }
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
