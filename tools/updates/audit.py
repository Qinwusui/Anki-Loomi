#!/usr/bin/env python3
"""只读检查一个或多个基准目录。可选 --number 逐个核对已归档补丁及验收证据。"""
import argparse
import logging
from pathlib import Path

import release

LOG = logging.getLogger("audit")


def examine(bases: list[Path], number: int | None) -> bool:
    """逐份检查，不按相同版本号合并结果。任一缺失都以失败退出。"""
    passed = True
    for base in bases:
        try:
            candidate = base / f"P{number}" if number is not None else None
            identity = release.audit(base, candidate)
            if candidate:
                release.verify_evidence(candidate, identity)
            label = "补丁与验收记录" if candidate else "仅基准，不代表补丁已通过"
            LOG.info("%s %s %s", base, identity["sha256"], label)
        except (OSError, ValueError, KeyError, TypeError):
            LOG.error("%s 未通过，请改发整包", base)
            passed = False
    return passed


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bases", nargs="+", type=Path)
    parser.add_argument("--number", type=int)
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    raise SystemExit(0 if examine(args.bases, args.number) else 1)
