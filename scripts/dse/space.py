"""Design space sampling strategies and safe AST constraint filtering."""

from __future__ import annotations

import ast
import itertools
import operator
import random
from abc import ABC, abstractmethod
from dataclasses import dataclass
from typing import Any

from config import apply_overrides, compute_config_id, get_by_dotpath, validate_config


_BIN_OPS = {
    ast.Add: operator.add,
    ast.Sub: operator.sub,
    ast.Mult: operator.mul,
    ast.Div: operator.truediv,
    ast.FloorDiv: operator.floordiv,
    ast.Mod: operator.mod,
}

_CMP_OPS = {
    ast.Eq: operator.eq,
    ast.NotEq: operator.ne,
    ast.Lt: operator.lt,
    ast.LtE: operator.le,
    ast.Gt: operator.gt,
    ast.GtE: operator.ge,
    ast.In: lambda a, b: a in b,
    ast.NotIn: lambda a, b: a not in b,
}


def _resolve_attr_chain(node: ast.AST) -> str:
    if isinstance(node, ast.Name):
        return node.id
    if isinstance(node, ast.Attribute):
        return f"{_resolve_attr_chain(node.value)}.{node.attr}"
    raise ValueError(f"Unsupported attribute expression in constraint: {ast.dump(node)}")


def eval_constraint(expr: str, cfg: dict[str, Any]) -> bool:
    """Safely evaluate a boolean constraint expression over dot-path config attributes."""

    def _eval(node: ast.AST) -> Any:
        if isinstance(node, ast.Expression):
            return _eval(node.body)
        if isinstance(node, ast.Constant):
            return node.value
        if isinstance(node, (ast.Name, ast.Attribute)):
            return get_by_dotpath(cfg, _resolve_attr_chain(node))
        if isinstance(node, ast.List):
            return [_eval(el) for el in node.elts]
        if isinstance(node, ast.Tuple):
            return tuple(_eval(el) for el in node.elts)
        if isinstance(node, ast.UnaryOp):
            if isinstance(node.op, ast.Not):
                return not bool(_eval(node.operand))
            if isinstance(node.op, ast.USub):
                return -_eval(node.operand)
            raise ValueError(f"Unsupported unary op: {node.op}")
        if isinstance(node, ast.BoolOp):
            if isinstance(node.op, ast.And):
                return all(bool(_eval(v)) for v in node.values)
            if isinstance(node.op, ast.Or):
                return any(bool(_eval(v)) for v in node.values)
            raise ValueError(f"Unsupported bool op: {node.op}")
        if isinstance(node, ast.BinOp):
            op_fn = _BIN_OPS.get(type(node.op))
            if op_fn is None:
                raise ValueError(f"Unsupported binary op: {node.op}")
            return op_fn(_eval(node.left), _eval(node.right))
        if isinstance(node, ast.Compare):
            left = _eval(node.left)
            for op, comp in zip(node.ops, node.comparators):
                op_fn = _CMP_OPS.get(type(op))
                if op_fn is None:
                    raise ValueError(f"Unsupported comparison op: {op}")
                right = _eval(comp)
                if not op_fn(left, right):
                    return False
                left = right
            return True
        raise ValueError(f"Disallowed AST node in constraint: {type(node).__name__}")

    tree = ast.parse(expr, mode="eval")
    return bool(_eval(tree))


@dataclass
class DesignPoint:
    trial_idx: int
    config_id: str
    overrides: dict[str, Any]
    config: dict[str, Any]


class Sampler(ABC):
    """Base interface for DSE samplers (extensible to Optuna / NSGA-II / BoTorch)."""

    @abstractmethod
    def generate(
        self,
        base_cfg: dict[str, Any],
        spec: dict[str, Any],
        max_trials: int | None = None,
    ) -> list[DesignPoint]:
        ...


class GridSampler(Sampler):
    def generate(
        self,
        base_cfg: dict[str, Any],
        spec: dict[str, Any],
        max_trials: int | None = None,
    ) -> list[DesignPoint]:
        space: dict[str, list[Any]] = spec.get("space", {})
        keys = list(space.keys())
        value_lists = [space[k] for k in keys]
        candidates = [dict(zip(keys, combo)) for combo in itertools.product(*value_lists)]
        return _filter_and_build(base_cfg, candidates, spec.get("constraints", []), max_trials)


class RandomSampler(Sampler):
    def generate(
        self,
        base_cfg: dict[str, Any],
        spec: dict[str, Any],
        max_trials: int | None = None,
    ) -> list[DesignPoint]:
        space: dict[str, list[Any]] = spec.get("space", {})
        keys = list(space.keys())
        rng = random.Random(spec.get("seed", 42))
        target_n = max_trials or int(spec.get("max_trials", 16))
        max_attempts = max(target_n * 20, 200)
        candidates = [
            {k: rng.choice(space[k]) for k in keys}
            for _ in range(max_attempts)
        ]
        return _filter_and_build(base_cfg, candidates, spec.get("constraints", []), target_n)


class ListSampler(Sampler):
    def generate(
        self,
        base_cfg: dict[str, Any],
        spec: dict[str, Any],
        max_trials: int | None = None,
    ) -> list[DesignPoint]:
        candidates = spec.get("points", [])
        return _filter_and_build(base_cfg, candidates, spec.get("constraints", []), max_trials)


def _filter_and_build(
    base_cfg: dict[str, Any],
    candidates: list[dict[str, Any]],
    constraints: list[str],
    max_trials: int | None,
) -> list[DesignPoint]:
    points: list[DesignPoint] = []
    seen_ids: set[str] = set()

    for ovr in candidates:
        cfg = apply_overrides(base_cfg, ovr)
        if not all(eval_constraint(expr, cfg) for expr in constraints):
            continue
        try:
            validate_config(cfg)
        except ValueError:
            continue

        cid = compute_config_id(cfg)
        if cid in seen_ids:
            continue
        seen_ids.add(cid)

        idx = len(points)
        cfg["name"] = f"{base_cfg.get('name', 'dse')}_t{idx:03d}_{cid}"
        points.append(DesignPoint(trial_idx=idx, config_id=cid, overrides=ovr, config=cfg))

        if max_trials is not None and len(points) >= max_trials:
            break

    return points


def build_sampler(strategy: str) -> Sampler:
    registry: dict[str, type[Sampler]] = {
        "grid": GridSampler,
        "random": RandomSampler,
        "list": ListSampler,
    }
    cls = registry.get(strategy)
    if cls is None:
        raise ValueError(f"Unknown DSE strategy '{strategy}'. Available: {', '.join(registry)}")
    return cls()
