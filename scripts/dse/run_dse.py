#!/usr/bin/env python3
"""OgreMagi Design Space Exploration (DSE) orchestration CLI.

Usage:
  python3 scripts/dse/run_dse.py --spec specs/dse/example_cache_sweep.yaml --dry-run
  python3 scripts/dse/run_dse.py --spec specs/dse/example_cache_sweep.yaml --resume
"""

from __future__ import annotations

import argparse
import csv
import datetime
import json
import sys
import time
from pathlib import Path
from typing import Any

# Allow running directly as `python3 scripts/dse/run_dse.py`
SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from config import REPO_ROOT, load_yaml_or_json, save_json, validate_config
from evaluators import build_evaluator
from space import DesignPoint, build_sampler


def flatten_row(pt: DesignPoint, metrics: dict[str, Any]) -> dict[str, Any]:
    row: dict[str, Any] = {
        "trial_idx": pt.trial_idx,
        "config_id": pt.config_id,
        "arch": pt.config["system"]["arch"],
    }
    for k, v in pt.overrides.items():
        row[f"param.{k}"] = v
    row.update(metrics)
    return row


def write_summary_outputs(out_dir: Path, exp_name: str, rows: list[dict[str, Any]]) -> None:
    # 1. JSONL (one complete JSON object per trial)
    jsonl_path = out_dir / "results.jsonl"
    with jsonl_path.open("w", encoding="utf-8") as f:
        for r in rows:
            f.write(json.dumps(r, sort_keys=True) + "\n")

    # 2. CSV (union of all keys in stable column order)
    csv_path = out_dir / "results.csv"
    all_keys: list[str] = []
    for r in rows:
        for k in r.keys():
            if k not in all_keys:
                all_keys.append(k)
    with csv_path.open("w", encoding="utf-8", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=all_keys)
        writer.writeheader()
        for r in rows:
            writer.writerow(r)

    # 3. Markdown report
    md_path = out_dir / "summary.md"
    now = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    lines = [
        f"# OgreMagi DSE Summary: `{exp_name}`",
        "",
        f"- Generated: `{now}`",
        f"- Total evaluated trials: `{len(rows)}`",
        "",
    ]
    if all_keys:
        lines.append("| " + " | ".join(all_keys) + " |")
        lines.append("| " + " | ".join(["---"] * len(all_keys)) + " |")
        for r in rows:
            vals = [str(r.get(k, "")) for k in all_keys]
            lines.append("| " + " | ".join(vals) + " |")
    lines.append("")
    md_text = "\n".join(lines)
    md_path.write_text(md_text, encoding="utf-8")

    print("\n" + md_text)
    print(f"[DSE] Saved results.csv  : {csv_path}")
    print(f"[DSE] Saved results.jsonl: {jsonl_path}")
    print(f"[DSE] Saved summary.md   : {md_path}")


def main() -> None:
    parser = argparse.ArgumentParser(description="OgreMagi Design Space Exploration Runner")
    parser.add_argument("--spec", type=Path, required=True, help="Path to DSE sweep YAML spec")
    parser.add_argument("--out-dir", type=Path, default=None, help="Output root directory")
    parser.add_argument("--max-trials", type=int, default=None, help="Cap number of sampled points")
    parser.add_argument("--dry-run", action="store_true", help="Expand & validate space without running evaluators")
    parser.add_argument("--resume", action="store_true", help="Reuse cached metrics.json for already completed trials")
    args = parser.parse_args()

    spec_path = args.spec if args.spec.is_absolute() else (REPO_ROOT / args.spec)
    spec = load_yaml_or_json(spec_path.resolve())

    exp_name = spec.get("name", spec_path.stem)
    base_cfg_path = Path(spec["base_config"])
    if not base_cfg_path.is_absolute():
        base_cfg_path = (REPO_ROOT / base_cfg_path).resolve()
    base_cfg = load_yaml_or_json(base_cfg_path)
    validate_config(base_cfg)

    strategy = spec.get("strategy", "grid")
    sampler = build_sampler(strategy)
    points = sampler.generate(base_cfg, spec, max_trials=args.max_trials)

    print(
        f"[DSE] Experiment '{exp_name}' | strategy={strategy} | "
        f"base={base_cfg_path.name} | valid points={len(points)}"
    )
    for pt in points:
        ovr_str = ", ".join(f"{k}={v}" for k, v in pt.overrides.items())
        print(f"  [{pt.trial_idx:03d}] id={pt.config_id}  {ovr_str}")

    if args.dry_run:
        print("[DSE] --dry-run complete (all sampled points passed schema & legality checks).")
        return

    dse_root = (REPO_ROOT / "build" / "dse").resolve()
    out_dir = args.out_dir.resolve() if args.out_dir else (dse_root / exp_name)
    out_dir.mkdir(parents=True, exist_ok=True)
    # Prevent FuseSoC from scanning build/
    build_root = REPO_ROOT / "build"
    if build_root.is_dir():
        (build_root / "FUSESOC_IGNORE").touch(exist_ok=True)

    evaluators = [build_evaluator(es, dse_root) for es in spec.get("evaluators", [])]
    rows: list[dict[str, Any]] = []

    for pt in points:
        trial_dir = out_dir / "trials" / f"t{pt.trial_idx:03d}_{pt.config_id}"
        trial_dir.mkdir(parents=True, exist_ok=True)
        cfg_file = trial_dir / "config.json"
        metrics_file = trial_dir / "metrics.json"
        save_json(pt.config, cfg_file)

        if args.resume and metrics_file.exists():
            print(f"[DSE] Skipping trial {pt.trial_idx:03d} ({pt.config_id}) -- cached metrics found.")
            metrics = json.loads(metrics_file.read_text(encoding="utf-8"))
        else:
            t0 = time.monotonic()
            print(f"\n[DSE] >>> Running trial {pt.trial_idx:03d} ({pt.config_id}) ...", flush=True)
            metrics = {}
            for ev in evaluators:
                ev_metrics = ev.evaluate(pt.config, cfg_file, trial_dir)
                metrics.update(ev_metrics)
            metrics["wall_sec"] = round(time.monotonic() - t0, 2)
            save_json(metrics, metrics_file)

        rows.append(flatten_row(pt, metrics))

    write_summary_outputs(out_dir, exp_name, rows)


if __name__ == "__main__":
    main()
