"""
QLoRA fine-tuning script for VeriDroid on Qwen/Qwen3.5-2B or Qwen/Qwen3.5-4B
(fallback: Qwen/Qwen3-4B-Instruct-2507) using Unsloth + TRL SFTTrainer.

Budget safety rule (from spec):
  1. Run `--probe-steps 200` first to measure actual tokens/sec on the rented GPU.
  2. Compute exact wall-clock hours * hourly price before launching the full 1-epoch run.
  3. Always train on bare JSON assistant targets with thinking disabled in the chat template.
"""

from __future__ import annotations

import argparse
import json
import time
from pathlib import Path


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser(description="VeriDroid QLoRA SFT trainer (Unsloth)")
    p.add_argument("--base-model", default="Qwen/Qwen3.5-4B", help="Qwen/Qwen3.5-2B, Qwen/Qwen3.5-4B, or Qwen/Qwen3-4B-Instruct-2507")
    p.add_argument("--train-jsonl", type=Path, required=True)
    p.add_argument("--output-dir", type=Path, default=Path("out"))
    p.add_argument("--merged-dir", type=Path, default=Path("merged"))
    p.add_argument("--max-seq-length", type=int, default=2048)
    p.add_argument("--lora-r", type=int, default=32)
    p.add_argument("--lora-alpha", type=int, default=32)
    p.add_argument("--lr", type=float, default=2e-4)
    p.add_argument("--batch-size", type=int, default=2)
    p.add_argument("--grad-accum", type=int, default=8)
    p.add_argument("--epochs", type=float, default=1.0)
    p.add_argument("--probe-steps", type=int, default=0, help="If >0, run only N steps to measure tok/s and cost")
    p.add_argument("--gpu-hourly-usd", type=float, default=0.45)
    return p.parse_args()


def main() -> None:
    args = parse_args()

    # Lazy imports so laptop environments without CUDA/Unsloth can still import & inspect this module
    from datasets import load_dataset
    from trl import SFTConfig, SFTTrainer
    from unsloth import FastLanguageModel
    from unsloth.chat_templates import train_on_responses_only

    model, tokenizer = FastLanguageModel.from_pretrained(
        model_name=args.base_model,
        max_seq_length=args.max_seq_length,
        load_in_4bit=True,
    )

    model = FastLanguageModel.get_peft_model(
        model,
        r=args.lora_r,
        lora_alpha=args.lora_alpha,
        lora_dropout=0,
        use_rslora=False,
        target_modules=[
            "q_proj",
            "k_proj",
            "v_proj",
            "o_proj",
            "gate_proj",
            "up_proj",
            "down_proj",
        ],
    )

    raw_ds = load_dataset("json", data_files=str(args.train_jsonl), split="train")

    def format_chat(example: dict) -> dict:
        # Explicitly disable thinking block if template supports enable_thinking=False
        try:
            text = tokenizer.apply_chat_template(
                example["messages"],
                tokenize=False,
                add_generation_prompt=False,
                enable_thinking=False,
            )
        except TypeError:
            text = tokenizer.apply_chat_template(
                example["messages"],
                tokenize=False,
                add_generation_prompt=False,
            )
        return {"text": text}

    ds = raw_ds.map(format_chat, remove_columns=raw_ds.column_names)

    sft_args = SFTConfig(
        output_dir=str(args.output_dir),
        dataset_text_field="text",
        max_seq_length=args.max_seq_length,
        per_device_train_batch_size=args.batch_size,
        gradient_accumulation_steps=args.grad_accum,
        learning_rate=args.lr,
        lr_scheduler_type="cosine",
        warmup_ratio=0.05,
        weight_decay=0.01,
        num_train_epochs=args.epochs,
        max_steps=args.probe_steps if args.probe_steps > 0 else -1,
        bf16=True,
        logging_steps=20,
        save_steps=1000,
        report_to="none",
    )

    trainer = SFTTrainer(
        model=model,
        processing_class=tokenizer,
        train_dataset=ds,
        args=sft_args,
    )
    trainer = train_on_responses_only(
        trainer,
        instruction_part="<|im_start|>user\n",
        response_part="<|im_start|>assistant\n",
    )

    t0 = time.time()
    result = trainer.train()
    elapsed = time.time() - t0

    if args.probe_steps > 0:
        eff_batch = args.batch_size * args.grad_accum
        total_steps = len(ds) / eff_batch
        est_hours = (elapsed / args.probe_steps) * total_steps / 3600.0
        est_cost = est_hours * args.gpu_hourly_usd
        print(
            json.dumps(
                {
                    "probe_steps": args.probe_steps,
                    "probe_seconds": round(elapsed, 1),
                    "estimated_full_epoch_hours": round(est_hours, 2),
                    "estimated_full_epoch_usd": round(est_cost, 2),
                    "train_loss": result.training_loss,
                },
                indent=2,
            )
        )
        return

    model.save_pretrained_merged(str(args.merged_dir), tokenizer, save_method="merged_16bit")
    print(f"Saved merged 16-bit checkpoint to {args.merged_dir}")


if __name__ == "__main__":
    main()
