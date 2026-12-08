#!/usr/bin/env python3
"""FuseSoC CAPI2 generator that invokes SpinalHDL (ogremagi.OgreMagiGen) via sbt.

Supports declarative YAML/JSON SoC configs:
  1. Environment override: OGREMAGI_CONFIG=/abs/or/rel/path/to/config.yaml|json (used by DSE)
  2. Core preset parameter: config_file (relative to hw/ogremagi/)
  3. Optional fallback parameters: arch / shared_ram_kb / l2_kb / l2_ways / with_debug
"""

import os
import shutil
import subprocess
from pathlib import Path

from fusesoc.capi2.generator import Generator


class OgreMagiSpinalGenerator(Generator):
    def run(self):
        core_dir = Path(self.files_root).resolve()
        hw_dir = core_dir.parent
        repo_root = hw_dir.parent
        out_dir = Path.cwd().resolve()

        # Prevent FuseSoC from re-scanning build/ generator_cache on subsequent runs
        build_dir = repo_root / "build"
        if build_dir.is_dir():
            (build_dir / "FUSESOC_IGNORE").touch(exist_ok=True)

        sbt_bin = shutil.which("sbt")
        if sbt_bin is None:
            raise RuntimeError(
                "Could not find 'sbt' in PATH. Please install sbt (or activate 'mico_env')."
            )

        gen_args = [f"--out-dir={out_dir}"]

        # Resolve YAML/JSON config file (OGREMAGI_CONFIG env var takes priority for DSE)
        env_cfg = os.environ.get("OGREMAGI_CONFIG", "").strip()
        core_cfg = self.config.get("config_file")
        if env_cfg:
            cfg_path = Path(env_cfg)
            if not cfg_path.is_absolute():
                cfg_path = (repo_root / cfg_path).resolve()
            gen_args.append(f"--config={cfg_path}")
        elif core_cfg:
            cfg_path = (core_dir / core_cfg).resolve()
            gen_args.append(f"--config={cfg_path}")

        # Optional explicit CLI overrides from .core generator parameters
        if "arch" in self.config:
            gen_args.append(f"--arch={self.config['arch']}")
        if "shared_ram_kb" in self.config:
            gen_args.append(f"--shared-ram-kb={int(self.config['shared_ram_kb'])}")
        if "l2_kb" in self.config:
            gen_args.append(f"--l2-kb={int(self.config['l2_kb'])}")
        if "l2_ways" in self.config:
            gen_args.append(f"--l2-ways={int(self.config['l2_ways'])}")
        if "with_debug" in self.config:
            gen_args.append(f"--with-debug={'true' if self.config['with_debug'] else 'false'}")

        sbt_cmd = [
            sbt_bin,
            "-batch",
            f"ogremagi/runMain ogremagi.OgreMagiGen {' '.join(gen_args)}",
        ]

        env = os.environ.copy()
        env.setdefault("SPINALHDL_PATH", str((hw_dir / "cpu/ext/SpinalHDL").resolve()))

        print(f"[gen_spinal_soc] Running in {hw_dir}: {' '.join(sbt_cmd)}", flush=True)
        subprocess.run(sbt_cmd, cwd=str(hw_dir), env=env, check=True)

        # Register all generated Verilog / SystemVerilog files with FuseSoC
        rtl_files = sorted(
            [p.name for p in out_dir.glob("*.v")] + [p.name for p in out_dir.glob("*.sv")]
        )
        if not rtl_files:
            raise RuntimeError(f"No Verilog files were generated in {out_dir}")

        files = [{f: {"file_type": "verilogSource"}} for f in rtl_files]
        self.add_files(files)


if __name__ == "__main__":
    gen = OgreMagiSpinalGenerator()
    gen.run()
    gen.write()
