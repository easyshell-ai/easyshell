#!/usr/bin/env python3
"""Produce a machine-readable reachability report for easyshell-agent.

The report is intentionally built from tools that are already part of the Go
supply chain: `govulncheck -json` gives the reachable vulnerability findings
and `go list -m -json all` records the resolved module graph.  The workflow
uploads the raw tool output together with a small summary, so a failed gate
still leaves evidence for triage.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

SCHEMA = "easyshell.agent-reachability/v1"


class ReportError(RuntimeError):
    pass


def utc_now() -> str:
    return datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return "sha256:" + digest.hexdigest()


def write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_name(path.name + ".tmp")
    temp.write_text(text, encoding="utf-8")
    os.replace(temp, path)


def write_json(path: Path, payload: Any) -> None:
    write_text(path, json.dumps(payload, indent=2, sort_keys=True) + "\n")


def parse_json_stream(text: str, label: str) -> list[dict[str, Any]]:
    """Parse the concatenated JSON objects emitted by govulncheck/go list."""
    stripped = text.lstrip()
    if not stripped:
        return []
    if stripped.startswith("["):
        try:
            value = json.loads(stripped)
        except json.JSONDecodeError as exc:
            raise ReportError(f"{label} is not valid JSON: {exc}") from exc
        if not isinstance(value, list):
            raise ReportError(f"{label} is not a JSON array")
        return value

    decoder = json.JSONDecoder()
    values: list[dict[str, Any]] = []
    index = 0
    while index < len(text):
        while index < len(text) and text[index].isspace():
            index += 1
        if index >= len(text):
            break
        try:
            value, index = decoder.raw_decode(text, index)
        except json.JSONDecodeError as exc:
            raise ReportError(f"{label} is not valid JSON near byte {index}: {exc}") from exc
        if not isinstance(value, dict):
            raise ReportError(f"{label} contains a non-object JSON value")
        values.append(value)
    return values


def run(command: list[str], cwd: Path) -> subprocess.CompletedProcess[str]:
    try:
        return subprocess.run(command, cwd=str(cwd), capture_output=True, text=True, check=False)
    except OSError as exc:
        raise ReportError(f"failed to run {' '.join(command)}: {exc}") from exc


def read_go_mod(module_dir: Path) -> dict[str, str]:
    path = module_dir / "go.mod"
    if not path.is_file():
        raise ReportError(f"go.mod not found in {module_dir}")
    text = path.read_text(encoding="utf-8")
    result: dict[str, str] = {}
    for key in ("module", "go", "toolchain"):
        match = re.search(rf"^{key}\s+(\S+)\s*$", text, re.MULTILINE)
        if match:
            result[key] = match.group(1)
    if "module" not in result:
        raise ReportError(f"go.mod has no module directive: {path}")
    return result


def summarize_findings(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
    findings: dict[str, dict[str, Any]] = {}
    for item in items:
        finding = item.get("finding")
        if not isinstance(finding, dict):
            continue
        osv = finding.get("osv")
        if not isinstance(osv, str) or not osv:
            continue
        record = findings.setdefault(
            osv,
            {"id": osv, "fixedVersion": finding.get("fixed_version", ""), "traces": []},
        )
        if not record["fixedVersion"] and finding.get("fixed_version"):
            record["fixedVersion"] = finding["fixed_version"]
        trace = finding.get("trace")
        if not isinstance(trace, list):
            continue
        for entry in trace:
            if not isinstance(entry, dict):
                continue
            compact = {
                key: entry[key]
                for key in ("module", "package", "function", "version")
                if isinstance(entry.get(key), str) and entry[key]
            }
            if compact and compact not in record["traces"]:
                record["traces"].append(compact)
    return [findings[key] for key in sorted(findings)]


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--module-dir", default="easyshell-agent")
    parser.add_argument("--output-dir", required=True)
    parser.add_argument("--govulncheck", default=os.environ.get("GOVULNCHECK", "govulncheck"))
    parser.add_argument("--go", default=os.environ.get("GO", "go"))
    parser.add_argument(
        "--allow-findings",
        action="store_true",
        help="write the report but exit 0 even when reachable vulnerabilities are found",
    )
    args = parser.parse_args(argv)

    module_dir = Path(args.module_dir).resolve()
    output_dir = Path(args.output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)

    summary: dict[str, Any] = {
        "schema": SCHEMA,
        "generatedAt": utc_now(),
        "module": {},
        "status": "error",
    }

    try:
        module = read_go_mod(module_dir)
        summary["module"] = {
            "path": module.get("module", ""),
            "go": module.get("go", ""),
            "toolchain": module.get("toolchain", ""),
        }

        version = run([args.govulncheck, "-version"], module_dir)
        version_text = (version.stdout or version.stderr or "").strip()
        write_text(output_dir / "govulncheck-version.txt", version_text + "\n")

        govulncheck = run([args.govulncheck, "-json", "./..."], module_dir)
        raw_path = output_dir / "govulncheck-raw.jsonl"
        write_text(raw_path, govulncheck.stdout)
        items = parse_json_stream(govulncheck.stdout, "govulncheck output")
        findings = summarize_findings(items)
        findings_path = output_dir / "govulncheck-findings.json"
        write_json(findings_path, findings)

        if govulncheck.returncode not in (0, 3):
            detail = (govulncheck.stderr or govulncheck.stdout or "").strip()
            raise ReportError(f"govulncheck failed with exit {govulncheck.returncode}: {detail}")
        if govulncheck.returncode == 3 and not findings:
            raise ReportError(
                "govulncheck reported vulnerabilities (exit 3) but no parseable finding records were produced"
            )

        modules = run([args.go, "list", "-m", "-json", "all"], module_dir)
        if modules.returncode != 0:
            detail = (modules.stderr or modules.stdout or "").strip()
            raise ReportError(f"go list failed with exit {modules.returncode}: {detail}")
        module_items = parse_json_stream(modules.stdout, "go list output")
        modules_path = output_dir / "go-modules.json"
        write_json(modules_path, module_items)

        go_version = run([args.go, "version"], module_dir)
        go_version_text = (go_version.stdout or go_version.stderr or "").strip()
        write_text(output_dir / "go-version.txt", go_version_text + "\n")

        summary["goVersion"] = go_version_text
        summary["govulncheck"] = {
            "version": version_text,
            "exitCode": govulncheck.returncode,
            "findingCount": len(findings),
            "findings": findings,
            "rawFile": raw_path.name,
            "rawSha256": sha256_file(raw_path),
            "findingsFile": findings_path.name,
            "findingsSha256": sha256_file(findings_path),
        }
        summary["modules"] = {
            "count": len(module_items),
            "file": modules_path.name,
            "sha256": sha256_file(modules_path),
        }
        summary["status"] = "vulnerable" if findings else "clean"
        write_json(output_dir / "summary.json", summary)

        if findings:
            print(f"govulncheck reported {len(findings)} reachable vulnerability identifier(s)")
            for finding in findings:
                print(f"  {finding['id']} (fixed: {finding['fixedVersion'] or 'unknown'})")
            if not args.allow_findings:
                return 1
        else:
            print("govulncheck reported no reachable vulnerabilities")
        return 0
    except (ReportError, OSError, ValueError) as exc:
        summary["error"] = str(exc)
        write_json(output_dir / "summary.json", summary)
        print(f"error: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
