"""Modular evaluators invoked by the OgreMagi DSE engine."""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
from abc import ABC, abstractmethod
from pathlib import Path
from typing import Any

from config import REPO_ROOT, compute_core_id

HW_DIR = REPO_ROOT / "hw"

# Regex parsers shared with run_perf_bench.py & OgreMagiSim output
RE_COREMARK = re.compile(r"([0-9]+(?:\.[0-9]+)?)\s+Coremark/MHz", re.IGNORECASE)
RE_DHRYSTONE = re.compile(r"DMIPS\s+per\s+Mhz:\s*([0-9]+(?:\.[0-9]+)?)", re.IGNORECASE)
RE_BLOCK_START = re.compile(
    r"=== OGREMAGI_PERF_START core=(\S+) bench=(\S+) isa=(\S+) param=(\S+) ==="
)
RE_BLOCK_END = re.compile(r"=== OGREMAGI_PERF_END core=(\S+) bench=(\S+) ===")
RE_IPC = re.compile(r"IPC\s*:\s*(\d+)\s*/\s*(\d+)\s+([0-9]+(?:\.[0-9]+)?)%")
RE_JB = re.compile(r"J/B\s*:\s*(\d+)\s*/\s*(\d+)\s+([0-9]+(?:\.[0-9]+)?)%")
RE_SIM_PASS_CYCLES = re.compile(r"\[PASS\]\s+(Test\d+)\b.*cycles\s*=\s*(\d+)")
RE_SOC_STATS_HEADER = re.compile(r"=== \[OgreMagiSim\] Stats for core '(\S+)' ===")


def _sbt_env() -> dict[str, str]:
    env = os.environ.copy()
    env.setdefault("SPINALHDL_PATH", str((HW_DIR / "cpu" / "ext" / "SpinalHDL").resolve()))
    return env


def _require_tool(name: str) -> str:
    path = shutil.which(name)
    if path is None:
        raise RuntimeError(f"Required tool '{name}' not found in PATH (activate 'mico_env' first).")
    return path


class Evaluator(ABC):
    """Base interface for DSE evaluators (perf, soc_sim, lint, synth_yosys, etc.)."""

    def __init__(self, spec: dict[str, Any], dse_root: Path):
        self.spec = spec
        self.dse_root = dse_root

    @abstractmethod
    def evaluate(self, cfg: dict[str, Any], cfg_path: Path, trial_dir: Path) -> dict[str, Any]:
        ...


class CorePerfEvaluator(Evaluator):
    """Runs OgreMagiPerfBench for selected cores & benchmarks with per-core hash caching."""

    def evaluate(self, cfg: dict[str, Any], cfg_path: Path, trial_dir: Path) -> dict[str, Any]:
        sbt_bin = _require_tool("sbt")
        cores: list[str] = self.spec.get("cores", ["big", "little"])
        benches: list[str] = self.spec.get("benches", ["dhrystone"])
        bench_arg = "all" if set(benches) == {"coremark", "dhrystone"} else benches[0]

        cache_dir = self.dse_root / "_core_perf_cache"
        cache_dir.mkdir(parents=True, exist_ok=True)
        ws_dir = self.dse_root / "_simWorkspace_perf"

        metrics: dict[str, Any] = {}

        for core in cores:
            # Skip 'little' if arch is single_big or sym_dual_big
            arch = cfg.get("system", {}).get("arch", "asym_dual")
            if core == "little" and arch != "asym_dual":
                continue

            core_key = f"{compute_core_id(cfg, core)}_{'_'.join(sorted(benches))}"
            cache_file = cache_dir / f"{core_key}.json"

            if cache_file.exists():
                cached = json.loads(cache_file.read_text(encoding="utf-8"))
                metrics.update(cached)
                metrics[f"perf_{core}_cache_hit"] = True
                continue

            cmd = [
                sbt_bin,
                "-batch",
                (
                    f"ogremagi/runMain ogremagi.OgreMagiPerfBench "
                    f"--core={core} --bench={bench_arg} "
                    f"--config={cfg_path.resolve()} "
                    f"--nax-dir={(HW_DIR / 'cpu' / 'ext' / 'NaxSoftware').resolve()} "
                    f"--workspace={ws_dir.resolve()}"
                ),
            ]
            proc = subprocess.run(
                cmd,
                cwd=str(HW_DIR),
                env=_sbt_env(),
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
            )
            (trial_dir / f"core_perf_{core}.log").write_text(proc.stdout, encoding="utf-8")
            if proc.returncode != 0:
                raise RuntimeError(
                    f"CorePerfEvaluator failed for core={core} (exit={proc.returncode}). "
                    f"See {trial_dir / f'core_perf_{core}.log'}"
                )

            core_metrics = self._parse_perf_stdout(proc.stdout, core)
            cache_file.write_text(json.dumps(core_metrics, indent=2) + "\n", encoding="utf-8")
            metrics.update(core_metrics)
            metrics[f"perf_{core}_cache_hit"] = False

        return metrics

    @staticmethod
    def _parse_perf_stdout(text: str, core: str) -> dict[str, Any]:
        out: dict[str, Any] = {}
        cur_bench = None
        buf: list[str] = []

        for line in text.splitlines():
            m_s = RE_BLOCK_START.search(line)
            if m_s:
                cur_bench = m_s.group(2)
                buf = []
                continue
            m_e = RE_BLOCK_END.search(line)
            if m_e and cur_bench is not None:
                block = "\n".join(buf)
                if cur_bench == "coremark":
                    m = RE_COREMARK.search(block)
                    if m:
                        out[f"{core}_coremark_per_mhz"] = float(m.group(1))
                elif cur_bench == "dhrystone":
                    m = RE_DHRYSTONE.search(block)
                    if m:
                        out[f"{core}_dhrystone_dmips_per_mhz"] = float(m.group(1))
                m_ipc = RE_IPC.search(block)
                if m_ipc:
                    commits, cycles = int(m_ipc.group(1)), int(m_ipc.group(2))
                    out[f"{core}_{cur_bench}_ipc"] = round(commits / cycles, 4) if cycles else None
                    out[f"{core}_{cur_bench}_cycles"] = cycles
                m_jb = RE_JB.search(block)
                if m_jb:
                    out[f"{core}_{cur_bench}_jb_miss_pct"] = float(m_jb.group(3))
                cur_bench = None
                buf = []
                continue
            if cur_bench is not None:
                buf.append(line)

        return out


class SocSimEvaluator(Evaluator):
    """Runs OgreMagiSim on the full SoC with a specified ELF workload."""

    def evaluate(self, cfg: dict[str, Any], cfg_path: Path, trial_dir: Path) -> dict[str, Any]:
        sbt_bin = _require_tool("sbt")
        elf_rel = self.spec["elf"]
        elf_path = Path(elf_rel)
        if not elf_path.is_absolute():
            elf_path = (REPO_ROOT / elf_path).resolve()
        if not elf_path.exists():
            raise FileNotFoundError(
                f"SocSimEvaluator ELF not found: {elf_path}. Build it first (e.g. make -C sw/tests/dual_coherency)."
            )

        pass_policy = self.spec.get("pass_policy", "all")
        timeout_cycles = int(self.spec.get("timeout_cycles", 500000))
        ws_dir = self.dse_root / "_simWorkspace_soc"

        cmd = [
            sbt_bin,
            "-batch",
            (
                f"ogremagi/runMain ogremagi.OgreMagiSim "
                f"--config={cfg_path.resolve()} "
                f"--load-elf={elf_path} "
                f"--pass-policy={pass_policy} "
                f"--timeout-cycles={timeout_cycles} "
                f"--print-stats "
                f"--workspace={ws_dir.resolve()}"
            ),
        ]
        proc = subprocess.run(
            cmd,
            cwd=str(HW_DIR),
            env=_sbt_env(),
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
        )
        log_file = trial_dir / f"soc_sim_{elf_path.stem}.log"
        log_file.write_text(proc.stdout, encoding="utf-8")

        metrics: dict[str, Any] = {
            "soc_sim_pass": proc.returncode == 0,
        }
        if proc.returncode != 0:
            raise RuntimeError(f"SocSimEvaluator failed (exit={proc.returncode}). See {log_file}")

        # Parse per-test cycle lines (e.g. [PASS] Test1 ... cycles = 36110)
        total_test_cycles = 0
        for m in RE_SIM_PASS_CYCLES.finditer(proc.stdout):
            tname = m.group(1).lower()
            cyc = int(m.group(2))
            metrics[f"soc_{tname}_cycles"] = cyc
            total_test_cycles += cyc
        if total_test_cycles > 0:
            metrics["soc_total_test_cycles"] = total_test_cycles

        # Parse per-core IPC & J/B miss from [OgreMagiSim] Stats blocks
        cur_core = None
        for line in proc.stdout.splitlines():
            m_hdr = RE_SOC_STATS_HEADER.search(line)
            if m_hdr:
                cur_core = m_hdr.group(1)
                continue
            if cur_core is not None:
                m_ipc = RE_IPC.search(line)
                if m_ipc:
                    commits, cycles = int(m_ipc.group(1)), int(m_ipc.group(2))
                    metrics[f"soc_{cur_core}_ipc"] = round(commits / cycles, 4) if cycles else None
                    metrics[f"soc_{cur_core}_cycles"] = cycles
                m_jb = RE_JB.search(line)
                if m_jb:
                    metrics[f"soc_{cur_core}_jb_miss_pct"] = float(m_jb.group(3))

        return metrics


class FuseSoCLintEvaluator(Evaluator):
    """Runs FuseSoC Verilator lint driven by OGREMAGI_CONFIG."""

    def evaluate(self, cfg: dict[str, Any], cfg_path: Path, trial_dir: Path) -> dict[str, Any]:
        fusesoc_bin = _require_tool("fusesoc")
        env = _sbt_env()
        env["OGREMAGI_CONFIG"] = str(cfg_path.resolve())
        cmd = [fusesoc_bin, "run", "--target=lint", "ogremagi:sys:ogremagi:0.1.0"]
        proc = subprocess.run(
            cmd,
            cwd=str(REPO_ROOT),
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
        )
        log_file = trial_dir / "fusesoc_lint.log"
        log_file.write_text(proc.stdout, encoding="utf-8")
        if proc.returncode != 0:
            raise RuntimeError(f"FuseSoCLintEvaluator failed (exit={proc.returncode}). See {log_file}")
        return {"lint_pass": True}


def build_evaluator(spec: dict[str, Any], dse_root: Path) -> Evaluator:
    etype = spec["type"]
    registry: dict[str, type[Evaluator]] = {
        "core_perf": CorePerfEvaluator,
        "soc_sim": SocSimEvaluator,
        "fusesoc_lint": FuseSoCLintEvaluator,
    }
    cls = registry.get(etype)
    if cls is None:
        raise ValueError(f"Unknown evaluator type '{etype}'. Available: {', '.join(registry)}")
    return cls(spec, dse_root)
