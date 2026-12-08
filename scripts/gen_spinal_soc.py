#!/usr/bin/env python3
"""FuseSoC CAPI2 generator that invokes SpinalHDL (ogremagi.OgreMagiGen) via sbt."""

import os
import shutil
import subprocess
import sys
from pathlib import Path

from fusesoc.capi2.generator import Generator


class OgreMagiSpinalGenerator(Generator):
    def run(self):
        arch = self.config.get("arch", "asym_dual")
        shared_ram_kb = int(self.config.get("shared_ram_kb", 64))
        little_priv_ram_kb = int(self.config.get("little_priv_ram_kb", 32))
        with_debug = bool(self.config.get("with_debug", False))

        # files_root points to hw/ogremagi/; sbt workspace lives one level up in hw/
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
                "Could not find 'sbt' in PATH. Please install sbt (or activate the conda/dev env containing sbt)."
            )

        gen_args = [
            f"--out-dir={out_dir}",
            f"--arch={arch}",
            f"--shared-ram-kb={shared_ram_kb}",
            f"--little-priv-ram-kb={little_priv_ram_kb}",
            f"--with-debug={'true' if with_debug else 'false'}",
        ]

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
