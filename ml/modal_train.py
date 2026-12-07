"""
Modal free-tier ($30/mo Starter credits) training & GGUF export app for VeriDroid M3.

Uses a persistent Modal Volume (`veridroid-m3`) so datasets, checkpoints, merged weights,
and quantized Q4_0 / Q4_K_M GGUFs persist across runs with zero laptop load.

Usage:
  # 1. Verify Modal setup & prepare DroidCall + sample calibration prompts on the Volume
  modal run ml/modal_train.py::prepare_droidcall

  # 2. Run a cheap 200-step throughput & cost probe (~3 min, <$0.15 of free credits)
  modal run ml/modal_train.py::train_qlora --base-model Qwen/Qwen3.5-2B --probe-steps 200

  # 3. Full 1-epoch QLoRA run on L40S / A100-40GB
  modal run ml/modal_train.py::train_qlora --base-model Qwen/Qwen3.5-2B --probe-steps 0

  # 4. Convert merged checkpoint -> imatrix Q4_0 & Q4_K_M GGUF on Modal CPU
  modal run ml/modal_train.py::export_gguf
"""

from __future__ import annotations

import json
import os
import subprocess
import time
from pathlib import Path

import modal

APP_NAME = "veridroid-m3"
VOLUME_NAME = "veridroid-m3-vol"
VOL_MOUNT = "/vol"

app = modal.App(APP_NAME)
vol = modal.Volume.from_name(VOLUME_NAME, create_if_missing=True)

train_image = (
    modal.Image.debian_slim(python_version="3.11")
    .apt_install("git", "curl", "cmake", "build-essential")
    .pip_install(
        "torch",
        "transformers>=4.49.0",
        "datasets>=3.0.0",
        "accelerate>=1.0.0",
        "peft>=0.14.0",
        "trl>=0.15.0",
        "bitsandbytes>=0.45.0",
        "unsloth",
        "huggingface_hub",
    )
    .add_local_dir("ml", remote_path="/root/veridroid/ml")
)


@app.function(
    image=train_image,
    volumes={VOL_MOUNT: vol},
    cpu=4,
    memory=8192,
    timeout=1800,
)
def prepare_droidcall() -> dict:
    """Downloads Apache-2.0 `mllmTeam/DroidCall` from Hugging Face and converts it to VeriDroid SFT JSONL."""
    import sys

    sys.path.insert(0, "/root/veridroid")
    from datasets import load_dataset
    from ml.convert_droidcall import convert_droidcall_row

    out_dir = Path(VOL_MOUNT) / "data"
    out_dir.mkdir(parents=True, exist_ok=True)
    out_path = out_dir / "droidcall_sft.jsonl"
    calib_path = out_dir / "calib_agent_prompts.txt"

    ds = load_dataset("mllmTeam/DroidCall", split="train")
    kept = 0
    dropped = 0
    calib_lines: list[str] = []

    with out_path.open("w", encoding="utf-8") as fout:
        for row in ds:
            conv = convert_droidcall_row(dict(row))
            if conv is None:
                dropped += 1
            else:
                fout.write(json.dumps(conv, ensure_ascii=False) + "\n")
                if len(calib_lines) < 300:
                    user_msg = next(m["content"] for m in conv["messages"] if m["role"] == "user")
                    calib_lines.append(user_msg.replace("\n", " "))
                kept += 1

    calib_path.write_text("\n".join(calib_lines) + "\n", encoding="utf-8")
    vol.commit()
    result = {
        "dataset": "mllmTeam/DroidCall",
        "kept": kept,
        "dropped": dropped,
        "out_path": str(out_path),
        "calib_lines": len(calib_lines),
    }
    print(json.dumps(result, indent=2))
    return result


@app.function(
    image=train_image,
    volumes={VOL_MOUNT: vol},
    gpu="L40S",
    timeout=6 * 3600,
)
def train_qlora(
    base_model: str = "Qwen/Qwen3.5-2B",
    train_relpath: str = "data/train.jsonl",
    probe_steps: int = 200,
    max_seq_length: int = 2048,
    lora_r: int = 32,
    gpu_hourly_usd: float = 1.95,
) -> dict:
    """Runs Unsloth QLoRA SFT (probe or full 1-epoch) on Modal L40S and saves merged 16-bit weights to Volume."""
    train_file = Path(VOL_MOUNT) / train_relpath
    if not train_file.is_file():
        # Fall back to DroidCall-only for quick smoke probe if merged train.jsonl isn't built yet
        fallback = Path(VOL_MOUNT) / "data" / "droidcall_sft.jsonl"
        if fallback.is_file():
            train_file = fallback
        else:
            raise FileNotFoundError(f"Missing {train_file}; run prepare_droidcall or upload train.jsonl first.")

    out_dir = Path(VOL_MOUNT) / "out"
    merged_dir = Path(VOL_MOUNT) / "merged" / base_model.split("/")[-1]
    out_dir.mkdir(parents=True, exist_ok=True)
    merged_dir.parent.mkdir(parents=True, exist_ok=True)

    cmd = [
        "python3",
        "/root/veridroid/ml/train_qlora.py",
        "--base-model",
        base_model,
        "--train-jsonl",
        str(train_file),
        "--output-dir",
        str(out_dir),
        "--merged-dir",
        str(merged_dir),
        "--max-seq-length",
        str(max_seq_length),
        "--lora-r",
        str(lora_r),
        "--lora-alpha",
        str(lora_r),
        "--probe-steps",
        str(probe_steps),
        "--gpu-hourly-usd",
        str(gpu_hourly_usd),
    ]
    t0 = time.time()
    subprocess.run(cmd, check=True, env={**os.environ, "PYTHONPATH": "/root/veridroid"})
    vol.commit()
    return {
        "base_model": base_model,
        "train_file": str(train_file),
        "probe_steps": probe_steps,
        "elapsed_sec": round(time.time() - t0, 1),
        "merged_dir": str(merged_dir),
    }


@app.function(
    image=train_image,
    volumes={VOL_MOUNT: vol},
    cpu=8,
    memory=16384,
    timeout=3600,
)
def export_gguf(model_subdir: str = "Qwen3.5-2B") -> dict:
    """Converts merged HF weights on Volume -> BF16 GGUF -> imatrix -> Q4_0 (primary) & Q4_K_M."""
    llama_dir = Path("/tmp/llama.cpp")
    if not llama_dir.exists():
        subprocess.run(
            ["git", "clone", "--depth", "1", "--branch", "v1.1.1", "https://github.com/ggml-org/llama.cpp.git", str(llama_dir)],
            check=True,
        )
        subprocess.run(
            ["cmake", "-B", str(llama_dir / "build"), "-S", str(llama_dir), "-DLLAMA_BUILD_TESTS=OFF", "-DLLAMA_BUILD_SERVER=OFF"],
            check=True,
        )
        subprocess.run(
            ["cmake", "--build", str(llama_dir / "build"), "--target", "llama-quantize", "llama-imatrix", "-j", "8"],
            check=True,
        )

    merged_dir = Path(VOL_MOUNT) / "merged" / model_subdir
    calib_file = Path(VOL_MOUNT) / "data" / "calib_agent_prompts.txt"
    models_dir = Path(VOL_MOUNT) / "models" / model_subdir
    models_dir.mkdir(parents=True, exist_ok=True)

    subprocess.run(
        [
            "bash",
            "/root/veridroid/ml/export_gguf.sh",
            str(llama_dir),
            str(merged_dir),
            str(calib_file),
            str(models_dir),
        ],
        check=True,
    )
    vol.commit()
    files = sorted(p.name for p in models_dir.glob("*.gguf"))
    return {"models_dir": str(models_dir), "files": files}
