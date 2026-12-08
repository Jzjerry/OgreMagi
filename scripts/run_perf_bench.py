#!/usr/bin/env python3
"""Standalone performance benchmark runner for OgreMagi BigCore & LittleCore.

Runs NaxSoftware baremetal CoreMark and Dhrystone against the exact BigCore and
LittleCore configs defined in hw/ogremagi/src/OgreMagiParam.scala, parses
CoreMark/MHz, DMIPS/MHz, IPC, cycles, and branch miss rate, and emits both a
terminal comparison table and JSON/Markdown reports under build/perf/.
"""

import argparse
import datetime
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parent.parent
HW_DIR = REPO_ROOT / "hw"
DEFAULT_OUT_DIR = REPO_ROOT / "build" / "perf"

RE_BLOCK_START = re.compile(
    r"=== OGREMAGI_PERF_START core=(\S+) bench=(\S+) isa=(\S+) param=(\S+) ==="
)
RE_BLOCK_END = re.compile(r"=== OGREMAGI_PERF_END core=(\S+) bench=(\S+) ===")
RE_COREMARK = re.compile(r"([0-9]+(?:\.[0-9]+)?)\s+Coremark/MHz", re.IGNORECASE)
RE_DHRYSTONE = re.compile(r"DMIPS\s+per\s+Mhz:\s*([0-9]+(?:\.[0-9]+)?)", re.IGNORECASE)
RE_IPC = re.compile(r"IPC\s*:\s*(\d+)\s*/\s*(\d+)\s+([0-9]+(?:\.[0-9]+)?)%")
RE_JB = re.compile(r"J/B\s*:\s*(\d+)\s*/\s*(\d+)\s+([0-9]+(?:\.[0-9]+)?)%")


def parse_bench_block(text: str, bench: str) -> dict:
    res = {
        "score": None,
        "metric": "CoreMark/MHz" if bench == "coremark" else "DMIPS/MHz",
        "commits": None,
        "cycles": None,
        "ipc": None,
        "jb_miss_pct": None,
    }

    if bench == "coremark":
        m = RE_COREMARK.search(text)
        if m:
            res["score"] = float(m.group(1))
    elif bench == "dhrystone":
        m = RE_DHRYSTONE.search(text)
        if m:
            res["score"] = float(m.group(1))

    m_ipc = RE_IPC.search(text)
    if m_ipc:
        commits = int(m_ipc.group(1))
        cycles = int(m_ipc.group(2))
        res["commits"] = commits
        res["cycles"] = cycles
        res["ipc"] = round(commits / cycles, 3) if cycles > 0 else None

    m_jb = RE_JB.search(text)
    if m_jb:
        res["jb_miss_pct"] = float(m_jb.group(3))

    return res


def extract_results(log_text: str) -> list:
    results = []
    cur_meta = None
    cur_lines = []

    for line in log_text.splitlines():
        m_start = RE_BLOCK_START.search(line)
        if m_start:
            cur_meta = {
                "core": m_start.group(1),
                "bench": m_start.group(2),
                "isa": m_start.group(3),
                "param": m_start.group(4),
            }
            cur_lines = []
            continue

        m_end = RE_BLOCK_END.search(line)
        if m_end and cur_meta is not None:
            block_text = "\n".join(cur_lines)
            parsed = parse_bench_block(block_text, cur_meta["bench"])
            results.append({**cur_meta, **parsed})
            cur_meta = None
            cur_lines = []
            continue

        if cur_meta is not None:
            cur_lines.append(line)

    return results


def run_core(
    core: str,
    bench: str,
    out_dir: Path,
    isa: str | None,
    with_wave: bool,
    sbt_bin: str,
    config_file: Path | None = None,
) -> list:
    bench_args = [
        f"--core={core}",
        f"--bench={bench}",
        f"--nax-dir={(HW_DIR / 'cpu' / 'ext' / 'NaxSoftware').resolve()}",
        f"--workspace={out_dir / 'simWorkspace'}",
    ]
    if config_file is not None:
        bench_args.append(f"--config={config_file.resolve()}")
    if isa:
        bench_args.append(f"--isa={isa}")
    if with_wave:
        bench_args.append("--with-wave")

    cmd = [
        sbt_bin,
        "-batch",
        f"ogremagi/runMain ogremagi.OgreMagiPerfBench {' '.join(bench_args)}",
    ]

    env = os.environ.copy()
    env.setdefault("SPINALHDL_PATH", str((HW_DIR / "cpu" / "ext" / "SpinalHDL").resolve()))

    print(f"\n[run_perf_bench] >>> Running core={core}, bench={bench}", flush=True)
    proc = subprocess.run(
        cmd,
        cwd=str(HW_DIR),
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
    )

    log_path = out_dir / f"{core}_{bench}.log"
    log_path.write_text(proc.stdout, encoding="utf-8")

    if proc.returncode != 0:
        print(proc.stdout[-4000:], file=sys.stderr)
        raise RuntimeError(
            f"Benchmark failed for core={core}, bench={bench} (exit={proc.returncode}). "
            f"Full log: {log_path}"
        )

    parsed = extract_results(proc.stdout)
    if not parsed:
        raise RuntimeError(f"No benchmark results parsed from {log_path}")
    return parsed


def format_markdown(results: list) -> str:
    now = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    lines = [
        "# OgreMagi Standalone Core Performance Report",
        "",
        f"- Generated: `{now}`",
        "- Harness: VexiiRiscv `TestBench` (ideal 1-cycle memory response, NaxSoftware baremetal)",
        "",
        "| Core | Benchmark | ISA | Score | IPC | Commits | Cycles | J/B Miss (%) | Config |",
        "| :--- | :--- | :--- | ---: | ---: | ---: | ---: | ---: | :--- |",
    ]
    for r in results:
        score_str = f"{r['score']:.3f} {r['metric']}" if r["score"] is not None else "N/A"
        ipc_str = f"{r['ipc']:.3f}" if r["ipc"] is not None else "N/A"
        commits_str = f"{r['commits']:,}" if r["commits"] is not None else "N/A"
        cycles_str = f"{r['cycles']:,}" if r["cycles"] is not None else "N/A"
        jb_str = f"{r['jb_miss_pct']:.1f}%" if r["jb_miss_pct"] is not None else "N/A"
        lines.append(
            f"| {r['core']} | {r['bench']} | {r['isa']} | {score_str} | "
            f"{ipc_str} | {commits_str} | {cycles_str} | {jb_str} | `{r['param']}` |"
        )
    lines.append("")
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(
        description="Run standalone CoreMark/Dhrystone benchmarks for OgreMagi BigCore & LittleCore."
    )
    parser.add_argument(
        "--core",
        choices=["big", "little", "all"],
        default="all",
        help="Core(s) to benchmark (default: all)",
    )
    parser.add_argument(
        "--bench",
        choices=["coremark", "dhrystone", "all"],
        default="all",
        help="Benchmark(s) to run (default: all)",
    )
    parser.add_argument(
        "--config",
        type=Path,
        default=None,
        help="Optional YAML/JSON SoC configuration file",
    )
    parser.add_argument(
        "--isa",
        default=None,
        help="Override NaxSoftware ISA subdirectory (e.g., rv32imac)",
    )
    parser.add_argument(
        "--out-dir",
        type=Path,
        default=DEFAULT_OUT_DIR,
        help=f"Output directory for logs and reports (default: {DEFAULT_OUT_DIR})",
    )
    parser.add_argument(
        "--with-wave",
        action="store_true",
        help="Enable FST waveform dumping during benchmark runs",
    )
    args = parser.parse_args()

    sbt_bin = shutil.which("sbt")
    if sbt_bin is None:
        sys.exit("Error: 'sbt' not found in PATH. Please run 'conda activate mico_env' first.")

    out_dir = args.out_dir.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    # Keep FuseSoC from scanning build/
    build_root = REPO_ROOT / "build"
    if build_root.is_dir():
        (build_root / "FUSESOC_IGNORE").touch(exist_ok=True)

    cores = ["big", "little"] if args.core == "all" else [args.core]
    all_results = []
    for core in cores:
        all_results.extend(
            run_core(core, args.bench, out_dir, args.isa, args.with_wave, sbt_bin, args.config)
        )

    json_path = out_dir / "perf_summary.json"
    md_path = out_dir / "perf_summary.md"
    json_path.write_text(json.dumps(all_results, indent=2) + "\n", encoding="utf-8")
    md_report = format_markdown(all_results)
    md_path.write_text(md_report, encoding="utf-8")

    print("\n" + md_report)
    print(f"[run_perf_bench] Saved JSON report: {json_path}")
    print(f"[run_perf_bench] Saved Markdown report: {md_path}")


if __name__ == "__main__":
    main()
