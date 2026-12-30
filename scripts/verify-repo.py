#!/usr/bin/env python3
"""Verify open-source repo hygiene: skill contract, markdown links, and zero internal leaks."""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
FORBIDDEN_PATTERNS = [
    re.compile(r"pholase", re.IGNORECASE),
    re.compile(r"/data_0[23]"),
    re.compile(r"10\.10\.10\.\d+"),
    re.compile(r"DevCode"),
    re.compile(r"warpspace", re.IGNORECASE),
    re.compile(r"cloudx_", re.IGNORECASE),
    re.compile(r"lumlase-build", re.IGNORECASE),
    re.compile(r"lumlase-iam", re.IGNORECASE),
    re.compile(r"trigger-build-worker", re.IGNORECASE),
    re.compile(r"Lumlase-Dev-PostgreSQL", re.IGNORECASE),
]
SKIP_DIRS = {".git", "target", "build", ".gradle", ".intellijPlatform", "node_modules", "sdk", "__pycache__"}
FORBIDDEN_EXTENSIONS = {".jar", ".zip", ".class"}
MD_LINK_RE = re.compile(r"\[[^\]]+\]\(([^)]+)\)")


def check_hygiene() -> list[str]:
    errors: list[str] = []
    for path in ROOT.rglob("*"):
        if any(part in SKIP_DIRS for part in path.parts):
            continue
        if not path.is_file():
            continue
        rel = path.relative_to(ROOT)
        if path.suffix.lower() in FORBIDDEN_EXTENSIONS:
            errors.append(f"Binary artifact committed: {rel}")
            continue
        if rel == Path("scripts/verify-repo.py"):
            continue
        try:
            text = path.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            continue
        for lineno, line in enumerate(text.splitlines(), 1):
            for pat in FORBIDDEN_PATTERNS:
                if pat.search(line):
                    errors.append(f"Forbidden pattern '{pat.pattern}' in {rel}:{lineno}")
    return errors


def check_skills() -> list[str]:
    errors: list[str] = []
    skill_root = ROOT / "skills/idea-psi-mcp"
    contract_path = skill_root / "runtime-contract.json"
    if not contract_path.is_file():
        return ["Missing skills/idea-psi-mcp/runtime-contract.json"]
    contract = json.loads(contract_path.read_text(encoding="utf-8"))
    for req in contract.get("requiredFiles", []):
        if not (skill_root / req).is_file():
            errors.append(f"Missing required skill file: skills/idea-psi-mcp/{req}")

    for md in skill_root.rglob("*.md"):
        text = md.read_text(encoding="utf-8")
        for match in MD_LINK_RE.finditer(text):
            target = match.group(1).strip()
            if target.startswith(("http://", "https://", "#", "mailto:")):
                continue
            target_file = target.split("#", 1)[0]
            if not target_file:
                continue
            resolved = (md.parent / target_file).resolve()
            if not resolved.exists():
                errors.append(f"Broken markdown link in {md.relative_to(ROOT)} -> {target}")
    return errors


def main() -> int:
    errors = check_hygiene() + check_skills()
    if errors:
        for err in errors:
            print(f"[FAIL] {err}", file=sys.stderr)
        return 1
    print("[PASS] Open-source repo hygiene, skill contract, and markdown links verified.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
