#!/usr/bin/env python3
"""Refuses a Maven Central publish unless every release control holds.

Maven runs this in the root module's `deploy` phase of the `release` profile, before
central-publishing-maven-plugin uploads anything. Run it by hand first:

    python scripts/release-guard.py

Checks (all must pass, see CONSTITUTION.md rule 12 and docs/RELEASING.md):
  1. The version is a plain release (X.Y.Z), not a SNAPSHOT or qualifier.
  2. Every module, the archetype default joltVersion and the four llms-extras.txt copies
     carry that version.
  3. The working tree is clean.
  4. HEAD is exactly the annotated tag vX.Y.Z.
  5. HEAD is on origin/main (fetched now).
  6. Every GitHub check run on HEAD finished successfully (needs the gh CLI).
  7. docs/RELEASE-X.Y.Z.md exists.
  8. X.Y.Z is not already on Maven Central (Central versions are immutable).
"""
from __future__ import annotations

import json
import re
import shutil
import subprocess
import sys
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GROUP_PATH = "io/github/thiru-1074"
MODULES = ["jolt-core", "jolt-auth", "jolt-mcp", "jolt-db", "jolt-dev", "jolt-archetype"]
LLMS_EXTRAS = [
    "llms-extras.txt",
    "jolt-core/src/main/resources/META-INF/llms-extras.txt",
    "jolt-archetype/src/main/resources/archetype-resources/llms-extras.txt",
    "jolt-starter/llms-extras.txt",
]
REPO = "THIRU-1074/custom-Http-Server"


def git(*args: str) -> str:
    return subprocess.run(
        ["git", *args], cwd=ROOT, capture_output=True, text=True, check=True
    ).stdout.strip()


def pom_version(path: Path) -> str:
    root = ET.parse(path).getroot()
    for child in root:
        if child.tag.split("}")[-1] == "version":
            return child.text.strip()
    for child in root:
        if child.tag.split("}")[-1] == "parent":
            for p in child:
                if p.tag.split("}")[-1] == "version":
                    return p.text.strip()
    raise ValueError(f"no version in {path}")


def check_versions(version: str) -> list[str]:
    errors = []
    if not re.fullmatch(r"\d+\.\d+\.\d+", version):
        errors.append(f"version {version} is not a plain release X.Y.Z")
    for module in MODULES:
        v = pom_version(ROOT / module / "pom.xml")
        if v != version:
            errors.append(f"{module}/pom.xml has {v}, expected {version}")
    meta = (
        ROOT / "jolt-archetype/src/main/resources/META-INF/maven/archetype-metadata.xml"
    ).read_text(encoding="utf-8")
    m = re.search(r'key="joltVersion">\s*<defaultValue>([^<]+)</defaultValue>', meta)
    if not m or m.group(1).strip() != version:
        errors.append(f"archetype default joltVersion is not {version}")
    texts = {p: (ROOT / p).read_text(encoding="utf-8") for p in LLMS_EXTRAS}
    if len(set(texts.values())) != 1:
        errors.append("the four llms-extras.txt copies differ")
    if f"-DarchetypeVersion={version}" not in texts[LLMS_EXTRAS[0]]:
        errors.append(f"llms-extras.txt does not name archetypeVersion {version}")
    return errors


def check_git(version: str) -> list[str]:
    errors = []
    if git("status", "--porcelain"):
        errors.append("working tree is not clean")
    tag = f"v{version}"
    head = git("rev-parse", "HEAD")
    try:
        tagged = git("rev-parse", f"{tag}^{{commit}}")
    except subprocess.CalledProcessError:
        return errors + [f"tag {tag} does not exist"]
    if tagged != head:
        errors.append(f"HEAD {head[:8]} is not tag {tag} ({tagged[:8]})")
    if git("cat-file", "-t", tag) != "tag":
        errors.append(f"tag {tag} is lightweight; use an annotated tag (git tag -a)")
    try:
        git("fetch", "--quiet", "origin", "main")
        subprocess.run(
            ["git", "merge-base", "--is-ancestor", head, "origin/main"], cwd=ROOT, check=True
        )
    except subprocess.CalledProcessError:
        errors.append("HEAD is not on origin/main; release only merged commits")
    return errors


def check_ci(head: str) -> list[str]:
    gh = shutil.which("gh")
    if not gh:
        return ["gh CLI not found; cannot confirm CI passed on HEAD"]
    res = subprocess.run(
        [gh, "api", f"repos/{REPO}/commits/{head}/check-runs?per_page=100"],
        cwd=ROOT,
        capture_output=True,
        text=True,
    )
    if res.returncode != 0:
        return [f"could not read check runs for {head[:8]}: {res.stderr.strip()}"]
    runs = json.loads(res.stdout).get("check_runs", [])
    if not runs:
        return [f"no CI check runs found on {head[:8]}"]
    bad = [
        f"{r['name']}={r.get('conclusion') or r.get('status')}"
        for r in runs
        if r.get("conclusion") not in ("success", "skipped", "neutral")
    ]
    return [f"CI not green on {head[:8]}: {', '.join(bad)}"] if bad else []


def check_notes(version: str) -> list[str]:
    notes = ROOT / "docs" / f"RELEASE-{version}.md"
    return [] if notes.is_file() else [f"{notes.relative_to(ROOT)} is missing"]


def check_not_on_central(version: str) -> list[str]:
    url = (
        f"https://repo1.maven.org/maven2/{GROUP_PATH}/jolt-core/{version}/"
        f"jolt-core-{version}.pom"
    )
    try:
        with urllib.request.urlopen(urllib.request.Request(url, method="HEAD"), timeout=20):
            return [f"{version} is already on Maven Central; versions are immutable"]
    except urllib.error.HTTPError as e:
        return [] if e.code == 404 else [f"Central check failed: HTTP {e.code}"]
    except urllib.error.URLError as e:
        return [f"Central check failed: {e.reason}"]


def main() -> int:
    version = pom_version(ROOT / "pom.xml")
    errors = check_versions(version) + check_git(version)
    errors += check_ci(git("rev-parse", "HEAD"))
    errors += check_notes(version) + check_not_on_central(version)
    if errors:
        print(f"release-guard: refusing to publish {version}:", file=sys.stderr)
        for e in errors:
            print(f"  - {e}", file=sys.stderr)
        return 1
    print(f"release-guard: {version} passes every release control")
    return 0


if __name__ == "__main__":
    sys.exit(main())
