#!/usr/bin/env python3
"""Cross-platform repository and staged-change linter for Jolt.

Usage:
  python scripts/jolt-lint.py           # full-repo mode
  python scripts/jolt-lint.py --staged  # pre-commit staged-blob mode
"""
from __future__ import annotations

import argparse
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

JAVA_PATH_RE = re.compile(r"^(jolt-[^/]+|examples/[^/]+)/src/(main|test)/.*\.java$")
STEP_COMMENT_RE = re.compile(r"//\s*Step\b")
TODO_COMMENT_RE = re.compile(r"(//|/\*|\*).*?\bTODO\b")
ISSUE_REF_RE = re.compile(r"#\d+")
RUNTIME_DEP_NONE_RE = re.compile(r"^test$")

SYSOUT_ALLOWLIST_EXACT = {
    "jolt-dev/src/main/java/in/jolt/dev/Dev.java",
}
SYSOUT_ALLOWLIST_PREFIXES = (
    "jolt-starter/",
    "jolt-archetype/",
)
# CodecTest.java intentionally encodes a literal 4-byte UTF-8 emoji to verify %F0%9F%98%80.
EMOJI_ALLOWLIST_EXACT = {
    "jolt-core/src/test/java/in/jolt/internal/http/CodecTest.java",
}

IGNORED_DIRS = {".git", "target", ".mvn", "node_modules", "__pycache__"}


def is_emoji(ch: str) -> bool:
    cp = ord(ch)
    return (0x1F300 <= cp <= 0x1FAFF) or (0x2600 <= cp <= 0x27BF)


def is_sysout_allowed(rel: str) -> bool:
    return rel in SYSOUT_ALLOWLIST_EXACT or rel.startswith(SYSOUT_ALLOWLIST_PREFIXES)


def is_emoji_checked(rel: str) -> bool:
    if rel in EMOJI_ALLOWLIST_EXACT:
        return False
    if JAVA_PATH_RE.match(rel):
        return True
    if rel.endswith(".md"):
        return True
    if rel.startswith("scripts/") and rel.endswith(".py"):
        return True
    if rel.startswith(".github/"):
        return True
    return False


def lint_text(rel: str, text: str) -> list[str]:
    violations: list[str] = []
    is_java = bool(JAVA_PATH_RE.match(rel))
    is_java_main = is_java and "/src/main/" in rel
    check_emoji = is_emoji_checked(rel)

    for lineno, line in enumerate(text.splitlines(), start=1):
        if is_java:
            if is_java_main and "System.out.print" in line and not is_sysout_allowed(rel):
                violations.append(f"{rel}:{lineno}: System.out is banned in src/main; use System.Logger")
            if "printStackTrace" in line:
                violations.append(f"{rel}:{lineno}: printStackTrace is banned; use System.Logger")
            if STEP_COMMENT_RE.search(line):
                violations.append(f"{rel}:{lineno}: narration comment '// Step' is banned")
            if TODO_COMMENT_RE.search(line) and not ISSUE_REF_RE.search(line):
                violations.append(f"{rel}:{lineno}: untracked TODO comment needs an issue ref like #12")
        if check_emoji and any(is_emoji(ch) for ch in line):
            violations.append(f"{rel}:{lineno}: emoji character is banned")
    return violations


def collect_staged_files() -> list[tuple[str, str]]:
    res = subprocess.run(
        ["git", "diff", "--cached", "--name-only", "--diff-filter=ACM"],
        cwd=ROOT,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=True,
    )
    items: list[tuple[str, str]] = []
    for raw in res.stdout.splitlines():
        rel = raw.strip().replace("\\", "/")
        if not rel:
            continue
        if not (JAVA_PATH_RE.match(rel) or is_emoji_checked(rel)):
            continue
        blob = subprocess.run(
            ["git", "show", f":{rel}"],
            cwd=ROOT,
            capture_output=True,
            check=True,
        )
        items.append((rel, blob.stdout.decode("utf-8", errors="replace")))
    return items


def walk_repo_files() -> list[tuple[str, str]]:
    items: list[tuple[str, str]] = []
    for path in sorted(ROOT.rglob("*")):
        if not path.is_file():
            continue
        rel = path.relative_to(ROOT).as_posix()
        parts = set(rel.split("/"))
        if parts & IGNORED_DIRS:
            continue
        if JAVA_PATH_RE.match(rel) or is_emoji_checked(rel):
            items.append((rel, path.read_text(encoding="utf-8", errors="replace")))
    return items


def check_meta_inf_parity() -> list[str]:
    violations: list[str] = []
    meta_dir = ROOT / "jolt-core/src/main/resources/META-INF"
    for name, required in (("llms.txt", True), ("llms-extras.txt", True), ("llms-agent.txt", False)):
        root_file = ROOT / name
        meta_file = meta_dir / name
        if not root_file.exists():
            if required:
                violations.append(f"{name}:1: required sheet missing at repository root")
            elif meta_file.exists():
                violations.append(f"{meta_file.relative_to(ROOT).as_posix()}:1: exists without root {name}")
            continue
        if not meta_file.exists():
            if required:
                violations.append(f"{meta_file.relative_to(ROOT).as_posix()}:1: missing META-INF copy of {name}")
            continue
        if root_file.read_bytes() != meta_file.read_bytes():
            violations.append(f"{meta_file.relative_to(ROOT).as_posix()}:1: differs byte-for-byte from {name}")
    return violations


def check_jolt_core_pom() -> list[str]:
    pom_path = ROOT / "jolt-core/pom.xml"
    rel = pom_path.relative_to(ROOT).as_posix()
    if not pom_path.exists():
        return [f"{rel}:1: missing jolt-core/pom.xml"]
    tree = ET.parse(pom_path)
    root = tree.getroot()
    violations: list[str] = []
    for child in root:
        if child.tag.split("}")[-1] != "dependencies":
            continue
        for dep in child:
            if dep.tag.split("}")[-1] != "dependency":
                continue
            group_id = ""
            artifact_id = ""
            scope = "compile"
            for field in dep:
                tag = field.tag.split("}")[-1]
                val = (field.text or "").strip()
                if tag == "groupId":
                    group_id = val
                elif tag == "artifactId":
                    artifact_id = val
                elif tag == "scope" and val:
                    scope = val
            if not RUNTIME_DEP_NONE_RE.match(scope):
                violations.append(
                    f"{rel}:1: jolt-core dependency {group_id}:{artifact_id} has non-test scope '{scope}'"
                )
    return violations


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Lint Jolt sources, docs, and invariants.")
    parser.add_argument("--staged", action="store_true", help="Check staged git blobs only.")
    args = parser.parse_args(argv)

    violations: list[str] = []
    entries = collect_staged_files() if args.staged else walk_repo_files()
    for rel, text in entries:
        violations.extend(lint_text(rel, text))

    if not args.staged:
        violations.extend(check_meta_inf_parity())
        violations.extend(check_jolt_core_pom())

    if violations:
        for v in violations:
            print(v, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
