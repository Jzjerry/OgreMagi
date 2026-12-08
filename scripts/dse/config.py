"""YAML/JSON configuration loading, dot-path overrides, validation, and hashing."""

from __future__ import annotations

import copy
import hashlib
import json
from pathlib import Path
from typing import Any

import yaml

REPO_ROOT = Path(__file__).resolve().parent.parent.parent
SCHEMA_PATH = REPO_ROOT / "specs" / "schema" / "ogremagi_soc.schema.json"


def load_yaml_or_json(path: Path) -> dict[str, Any]:
    with path.open("r", encoding="utf-8") as f:
        data = yaml.safe_load(f)
    if not isinstance(data, dict):
        raise ValueError(f"Expected top-level mapping in {path}, got {type(data).__name__}")
    return data


def save_json(data: dict[str, Any], path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def get_by_dotpath(cfg: dict[str, Any], dotpath: str) -> Any:
    cur: Any = cfg
    for part in dotpath.split("."):
        if not isinstance(cur, dict) or part not in cur:
            raise KeyError(f"Config path '{dotpath}' not found (missing '{part}')")
        cur = cur[part]
    return cur


def set_by_dotpath(cfg: dict[str, Any], dotpath: str, value: Any) -> None:
    parts = dotpath.split(".")
    cur: Any = cfg
    for part in parts[:-1]:
        if part not in cur or not isinstance(cur[part], dict):
            raise KeyError(f"Config path '{dotpath}' invalid at parent '{part}'")
        cur = cur[part]
    if parts[-1] not in cur:
        raise KeyError(f"Unknown leaf key '{parts[-1]}' in config path '{dotpath}'")
    cur[parts[-1]] = copy.deepcopy(value)


def apply_overrides(base_cfg: dict[str, Any], overrides: dict[str, Any]) -> dict[str, Any]:
    cfg = copy.deepcopy(base_cfg)
    for dotpath, value in overrides.items():
        set_by_dotpath(cfg, dotpath, value)
    return cfg


def canonical_hash(obj: Any, length: int = 10) -> str:
    payload = json.dumps(obj, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(payload).hexdigest()[:length]


def compute_config_id(cfg: dict[str, Any]) -> str:
    """Hash all hardware/simulation-relevant fields (ignoring cosmetic name/description)."""
    hw_view = {
        "schema_version": cfg.get("schema_version", 1),
        "system": cfg.get("system", {}),
        "memory_hierarchy": cfg.get("memory_hierarchy", {}),
        "cores": cfg.get("cores", {}),
    }
    return canonical_hash(hw_view, length=10)


def compute_core_id(cfg: dict[str, Any], core_name: str) -> str:
    """Hash a single core's microarchitecture + coherency setting for CorePerf caching."""
    core_view = {
        "core": cfg["cores"][core_name],
        "coherency": cfg.get("memory_hierarchy", {}).get("coherency", True),
    }
    return f"{core_name}_{canonical_hash(core_view, length=10)}"


def _is_pow2(n: int) -> bool:
    return isinstance(n, int) and not isinstance(n, bool) and n > 0 and (n & (n - 1)) == 0


def validate_config(cfg: dict[str, Any]) -> None:
    """Validate against JSON Schema (if jsonschema installed) + built-in hardware legality checks."""
    try:
        import jsonschema  # type: ignore

        schema = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))
        jsonschema.validate(instance=cfg, schema=schema)
    except ImportError:
        # Lightweight built-in structural validation when jsonschema isn't installed
        for req in ("schema_version", "name", "system", "memory_hierarchy", "cores"):
            if req not in cfg:
                raise ValueError(f"Missing required top-level key '{req}'")
        if cfg["schema_version"] != 1:
            raise ValueError(f"Unsupported schema_version: {cfg['schema_version']}")
        arch = cfg["system"].get("arch")
        if arch not in ("asym_dual", "single_big", "sym_dual_big"):
            raise ValueError(f"Invalid system.arch: {arch}")

    # Hardware-specific legality rules (mirrored in OgreMagiConfigLoader.scala)
    mh = cfg.get("memory_hierarchy", {})
    coherency = mh.get("coherency", True)
    l2 = mh.get("l2", {})
    if l2.get("enable", True) and l2.get("size_kb", 0) > 0:
        if not coherency:
            raise ValueError("memory_hierarchy.l2.enable=true requires coherency=true")
        if not _is_pow2(l2.get("ways", 4)):
            raise ValueError(f"memory_hierarchy.l2.ways must be power of 2, got {l2.get('ways')}")

    for cname in ("big", "little"):
        core = cfg["cores"][cname]
        if core.get("late_alu", False) and core.get("allow_bypass_from", 0) != 0:
            raise ValueError(f"cores.{cname}: late_alu=true requires allow_bypass_from=0")
        fl1 = core.get("fetch_l1", {})
        if fl1.get("enable", True):
            if not _is_pow2(fl1.get("sets", 64)) or not _is_pow2(fl1.get("ways", 4)):
                raise ValueError(f"cores.{cname}.fetch_l1 sets/ways must be powers of 2")
        ll1 = core.get("lsu_l1", {})
        if ll1.get("enable", True):
            if not _is_pow2(ll1.get("sets", 64)) or not _is_pow2(ll1.get("ways", 4)):
                raise ValueError(f"cores.{cname}.lsu_l1 sets/ways must be powers of 2")
            if coherency and ll1.get("writeback_count", 2) < 2:
                raise ValueError(f"cores.{cname}.lsu_l1 coherent mode requires writeback_count >= 2")
