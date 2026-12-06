#!/usr/bin/env bash
# M0 On-Device Benchmark Script (run over ADB once phone is connected).
# Measures prefill (pp) and decode (tg) tok/s at 512, 2048, and 4096 prompt tokens
# for Q4_0 (ARM i8mm prefill candidate) vs Q4_K_M, and 4 vs 6 big-core threads.
#
# Usage:
#   ./tools/bench_on_device.sh /data/local/tmp/llama-bench /data/local/tmp/models

set -euo pipefail

BENCH_BIN="${1:-/data/local/tmp/llama-bench}"
MODELS_DIR="${2:-/data/local/tmp/models}"

echo "=== VeriDroid M0 On-Device Prefill/Decode Benchmark ==="
echo "Device: $(adb shell getprop ro.product.model | tr -d '\r') (Android $(adb shell getprop ro.build.version.release | tr -d '\r'))"
echo "SoC:    $(adb shell getprop ro.soc.model | tr -d '\r')"
echo ""

for MODEL in "$MODELS_DIR"/*.gguf; do
  NAME="$(basename "$MODEL")"
  for THREADS in 4 6; do
    echo "--- Model: $NAME | Threads: $THREADS ---"
    adb shell "$BENCH_BIN -m '$MODEL' -t $THREADS -p 512,2048,4096 -n 64 -r 3 -o md"
    echo ""
  done
done
