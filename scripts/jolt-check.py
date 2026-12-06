#!/usr/bin/env python3
"""Cross-platform self-sustaining verification runner for Jolt.

Default stages:
  1. scripts/jolt-lint.py
  2. benchmarks/guard/token-guard.py
  3. jolt-core zero-runtime-dependency check (mvn -B -pl jolt-core dependency:list -DincludeScope=runtime)
  4. mvn -B verify

With --full, also runs:
  5. mvn -B -P release verify -Dgpg.skip=true
  6. jolt-archetype smoke test (install, generate into temp dir, mvn -B test, cleanup)
  7. jolt-starter build against the installed modules (mvn -B -f jolt-starter/pom.xml test)

Use --skip-maven for a quick Python-only smoke run.
"""
from __future__ import annotations

import argparse
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RESOLVED_DEP_RE = re.compile(r"^(?:\[INFO\]\s+)?[^:\s]+:[^:\s]+:[^:\s]+:[^:\s]+:(compile|runtime)(?:\s|$)")


def find_mvn() -> str | None:
    return shutil.which("mvn.cmd") or shutil.which("mvn")


def read_pom_version() -> str:
    tree = ET.parse(ROOT / "pom.xml")
    root = tree.getroot()
    for child in root:
        if child.tag.split("}")[-1] == "version" and child.text:
            return child.text.strip()
    raise RuntimeError("Could not read <version> from root pom.xml")


def run_cmd(cmd: list[str], cwd: Path = ROOT, capture: bool = False) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        cmd,
        cwd=cwd,
        text=True,
        encoding="utf-8",
        errors="replace",
        capture_output=capture,
    )


def stage_lint() -> bool:
    res = run_cmd([sys.executable, str(ROOT / "scripts/jolt-lint.py")])
    return res.returncode == 0


def stage_token_guard() -> bool:
    res = run_cmd([sys.executable, str(ROOT / "benchmarks/guard/token-guard.py")])
    return res.returncode == 0


def stage_zero_runtime_deps(mvn: str) -> bool:
    res = run_cmd(
        [mvn, "-B", "-pl", "jolt-core", "dependency:list", "-DincludeScope=runtime"],
        capture=True,
    )
    if res.stdout:
        print(res.stdout, end="")
    if res.stderr:
        print(res.stderr, end="", file=sys.stderr)
    if res.returncode != 0:
        return False
    bad = [line.strip() for line in res.stdout.splitlines() if RESOLVED_DEP_RE.match(line.strip())]
    if bad:
        print("ERROR: jolt-core resolved non-test runtime dependencies:", file=sys.stderr)
        for line in bad:
            print(f"  {line}", file=sys.stderr)
        return False
    return True


def stage_mvn_verify(mvn: str) -> bool:
    return run_cmd([mvn, "-B", "verify"]).returncode == 0


def stage_release_verify(mvn: str) -> bool:
    return run_cmd([mvn, "-B", "-P", "release", "verify", "-Dgpg.skip=true"]).returncode == 0


def stage_archetype_smoke(mvn: str) -> bool:
    install_res = run_cmd([mvn, "-B", "-q", "install", "-DskipTests"])
    if install_res.returncode != 0:
        return False
    version = read_pom_version()
    tmp_dir = Path(tempfile.mkdtemp(prefix="jolt-archetype-smoke-"))
    try:
        gen_res = run_cmd(
            [
                mvn,
                "-B",
                "archetype:generate",
                "-DgroupId=com.example",
                "-DartifactId=smoke-app",
                "-Dversion=0.1.0",
                "-DarchetypeGroupId=io.github.thiru-1074",
                "-DarchetypeArtifactId=jolt-archetype",
                f"-DarchetypeVersion={version}",
                f"-DjoltVersion={version}",
            ],
            cwd=tmp_dir,
        )
        if gen_res.returncode != 0:
            return False
        app_dir = tmp_dir / "smoke-app"
        if not app_dir.is_dir():
            print("ERROR: archetype:generate did not create smoke-app directory", file=sys.stderr)
            return False
        test_res = run_cmd([mvn, "-B", "test"], cwd=app_dir)
        return test_res.returncode == 0
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)


def stage_starter_build(mvn: str) -> bool:
    return run_cmd([mvn, "-B", "-f", str(ROOT / "jolt-starter" / "pom.xml"), "test"]).returncode == 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run Jolt verification stages.")
    parser.add_argument("--full", action="store_true", help="Also run release verify and archetype smoke test.")
    parser.add_argument("--skip-maven", action="store_true", help="Skip Maven stages (Python guards only).")
    args = parser.parse_args(argv)

    stages: list[tuple[str, callable]] = [
        ("jolt-lint", stage_lint),
        ("token-guard", stage_token_guard),
    ]

    if not args.skip_maven:
        mvn = find_mvn()
        if not mvn:
            print("ERROR: mvn / mvn.cmd not found on PATH (use --skip-maven for Python-only checks)", file=sys.stderr)
            return 1
        stages.extend(
            [
                ("jolt-core-zero-deps", lambda m=mvn: stage_zero_runtime_deps(m)),
                ("mvn-verify", lambda m=mvn: stage_mvn_verify(m)),
            ]
        )
        if args.full:
            stages.extend(
                [
                    ("mvn-release-verify", lambda m=mvn: stage_release_verify(m)),
                    ("archetype-smoke", lambda m=mvn: stage_archetype_smoke(m)),
                    ("starter-build", lambda m=mvn: stage_starter_build(m)),
                ]
            )

    results: list[tuple[str, bool]] = []
    for name, fn in stages:
        print(f"=== Stage: {name} ===")
        ok = fn()
        results.append((name, ok))
        print(f"=== Result: {name} -> {'PASS' if ok else 'FAIL'} ===")

    print("\nSummary:")
    failed = False
    for name, ok in results:
        status = "PASS" if ok else "FAIL"
        print(f"  {name}: {status}")
        if not ok:
            failed = True
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
