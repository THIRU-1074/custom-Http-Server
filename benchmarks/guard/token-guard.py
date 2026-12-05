#!/usr/bin/env python3
"""Conciseness and sheet-budget guard for llms*.txt and the Jolt todo benchmark app.

Enforces hard tokenizer-agnostic character caps on progressive-disclosure sheets:
  - llms.txt <= 8000 chars
  - llms-extras.txt <= 12000 chars
  - llms-agent.txt <= 8000 chars (checked when present)
Warns ([WARN]) if any sheet exceeds 85% of its character cap, and verifies that any
bundled jolt-core/src/main/resources/META-INF/<sheet> copy matches the root file.

Checks benchmarks/tokens/jolt boilerplate conciseness via non-whitespace character count
(fail if growth > +5% over jolt_app_nonws_chars in benchmarks/guard/token-baseline.json).
When tiktoken is installed, prints informational cl100k_base token counts alongside chars.

  python benchmarks/guard/token-guard.py
  python benchmarks/guard/token-guard.py --write-baseline   # after an intended, reviewed increase
"""
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
APP = ROOT / "benchmarks/tokens/jolt"
META_INF = ROOT / "jolt-core/src/main/resources/META-INF"
BASELINE = HERE / "token-baseline.json"

SHEET_LIMITS_CHARS = {
    "llms.txt": 8000,
    "llms-extras.txt": 12000,
    "llms-agent.txt": 8000,
}
REQUIRED_SHEETS = {"llms.txt", "llms-extras.txt"}
WARN_RATIO = 0.85
APP_GROWTH = 0.05


def load_optional_tiktoken():
    try:
        import tiktoken

        enc = tiktoken.get_encoding("cl100k_base")
        return lambda s: len(enc.encode(s))
    except Exception:
        return None


def nonws_chars(text: str) -> int:
    return len("".join(text.split()))


def app_files():
    return sorted((APP / "src/main").rglob("*.java")) + [APP / "pom.xml"]


def collect_sheets():
    sheets = {}
    for name, cap in SHEET_LIMITS_CHARS.items():
        path = ROOT / name
        if path.exists() or name in REQUIRED_SHEETS:
            sheets[name] = (path, cap)
    return sheets


def main():
    tok_count = load_optional_tiktoken()
    if tok_count is not None:
        print("Informational tokenizer: tiktoken cl100k_base")
    else:
        print("Informational tokenizer: tiktoken unavailable (char-based checks only)")

    failed = False
    sheets = collect_sheets()
    sheet_chars = {}

    for name, (path, cap) in sheets.items():
        if not path.exists():
            print(f"FAIL: required sheet {name} is missing")
            failed = True
            continue
        text = path.read_text(encoding="utf-8")
        chars = len(text)
        sheet_chars[name] = chars
        pct = chars / cap
        tok_info = f", {tok_count(text)} cl100k_base tokens" if tok_count else ""
        print(f"{name}: {chars} / {cap} chars ({pct:.1%}{tok_info})")
        if chars > cap:
            print(f"FAIL: {name} is {chars} chars, over the {cap} char limit. Tighten the text.")
            failed = True
        elif pct > WARN_RATIO:
            print(f"[WARN] {name} exceeds {WARN_RATIO:.0%} of its {cap} char cap ({chars}/{cap}).")

        meta_path = META_INF / name
        if meta_path.exists() and meta_path.read_bytes() != path.read_bytes():
            print(f"FAIL: {meta_path.relative_to(ROOT).as_posix()} differs from {name}")
            failed = True

    files = app_files()
    nonws_parts = {}
    tok_parts = {}
    for p in files:
        rel = p.relative_to(APP).as_posix()
        txt = p.read_text(encoding="utf-8")
        nonws_parts[rel] = nonws_chars(txt)
        if tok_count is not None:
            tok_parts[rel] = tok_count(txt)

    app_nonws = sum(nonws_parts.values())
    app_tok_info = f" ({sum(tok_parts.values())} cl100k_base tokens)" if tok_count else ""
    print(f"jolt todo app non-whitespace chars: {app_nonws}{app_tok_info}")
    for rel, cnt in nonws_parts.items():
        extra = f" ({tok_parts[rel]} tokens)" if tok_count else ""
        print(f"  {rel}: {cnt} nonws chars{extra}")

    base = json.loads(BASELINE.read_text(encoding="utf-8")) if BASELINE.exists() else {}

    if "--write-baseline" in sys.argv:
        updated = dict(base)
        if tok_count is not None:
            llms_path = ROOT / "llms.txt"
            updated["tokenizer"] = "tiktoken cl100k_base"
            if llms_path.exists():
                updated["llms_txt"] = tok_count(llms_path.read_text(encoding="utf-8"))
            updated["jolt_app_total"] = sum(tok_parts.values())
            updated["jolt_app_files"] = tok_parts
        updated["jolt_app_nonws_chars"] = app_nonws
        updated["jolt_app_nonws_files"] = nonws_parts
        updated["llms_limits_chars"] = dict(SHEET_LIMITS_CHARS)
        updated["llms_sheets_chars"] = sheet_chars
        BASELINE.write_text(json.dumps(updated, indent=2) + "\n", encoding="utf-8")
        print("wrote token-baseline.json")
        return 0

    baseline_nonws = base.get("jolt_app_nonws_chars")
    if baseline_nonws is None:
        print("FAIL: token-baseline.json is missing jolt_app_nonws_chars")
        failed = True
    else:
        limit = baseline_nonws * (1 + APP_GROWTH)
        growth = app_nonws / baseline_nonws - 1
        print(f"app nonws chars vs baseline {baseline_nonws}: {growth:+.1%} (limit +{APP_GROWTH:.0%})")
        if app_nonws > limit:
            print(
                "FAIL: Jolt todo app grew more than 5% over baseline non-whitespace chars. "
                "Keep the API small, or refresh the baseline in a reviewed commit if intended."
            )
            failed = True

    print("FAIL" if failed else "OK")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
