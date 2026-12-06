#!/usr/bin/env bash
# Manual pinned llama.cpp GGUF export + imatrix quantization for VeriDroid.
# Produces:
#   - agent-Q4_K_M.gguf        (quality baseline with imatrix)
#   - agent-Q4_0.gguf          (ARM i8mm prefill-speed candidate with imatrix)
#   - agent-Q4_K_M-noimat.gguf (control without imatrix)

set -euo pipefail

LLAMA_CPP_DIR="${1:-./llama/src/main/cpp/llama.cpp}"
MERGED_DIR="${2:-./merged}"
CALIB_FILE="${3:-./data/calib_agent_prompts.txt}"
OUT_DIR="${4:-./models}"

mkdir -p "$OUT_DIR"

echo "[1/4] Converting merged Hugging Face checkpoint -> BF16 GGUF..."
python3 "$LLAMA_CPP_DIR/convert_hf_to_gguf.py" \
  --outfile "$OUT_DIR/agent-bf16.gguf" \
  --outtype bf16 \
  "$MERGED_DIR"

echo "[2/4] Computing importance matrix from held-out agent prompts..."
"$LLAMA_CPP_DIR/build/bin/llama-imatrix" \
  -m "$OUT_DIR/agent-bf16.gguf" \
  -f "$CALIB_FILE" \
  -o "$OUT_DIR/agent.imatrix"

echo "[3/4] Quantizing Q4_K_M (imatrix), Q4_0 (i8mm prefill candidate), and Q4_K_M control..."
"$LLAMA_CPP_DIR/build/bin/llama-quantize" --imatrix "$OUT_DIR/agent.imatrix" \
  "$OUT_DIR/agent-bf16.gguf" "$OUT_DIR/agent-Q4_K_M.gguf" Q4_K_M

"$LLAMA_CPP_DIR/build/bin/llama-quantize" --imatrix "$OUT_DIR/agent.imatrix" \
  "$OUT_DIR/agent-bf16.gguf" "$OUT_DIR/agent-Q4_0.gguf" Q4_0

"$LLAMA_CPP_DIR/build/bin/llama-quantize" \
  "$OUT_DIR/agent-bf16.gguf" "$OUT_DIR/agent-Q4_K_M-noimat.gguf" Q4_K_M

echo "[4/4] SHA-256 checksums:"
sha256sum "$OUT_DIR"/agent-Q4*.gguf
