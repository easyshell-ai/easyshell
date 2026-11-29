#!/usr/bin/env python3
"""Unit tests for scripts/agent-reachability-report.py (fake Go tools)."""
from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPT = ROOT / "scripts" / "agent-reachability-report.py"

GOVULNCHECK = """#!/usr/bin/env python3
import json, os, sys
if "-version" in sys.argv:
    print("Go: go1.26.0")
    print("Scanner: v1.1.4")
    sys.exit(0)
fail_mode = os.environ.get("FAKE_GOVULNCHECK", "findings")
print(json.dumps({"config": {"protocol_version": "v1.0.0"}}))
if fail_mode == "error":
    print("govulncheck database load failed", file=sys.stderr)
    sys.exit(2)
if fail_mode == "findings":
    print(json.dumps({"finding": {
        "osv": "GO-2026-0001",
        "fixed_version": "v1.2.3",
        "trace": [{
            "module": "example.com/dependency",
            "package": "example.com/dependency/pkg",
            "function": "Reachable",
            "version": "v1.0.0"
        }]
    }}))
    sys.exit(3)
sys.exit(0)
"""

GO = """#!/usr/bin/env python3
import json, sys
if sys.argv[1:3] == ["list", "-m"]:
    print(json.dumps({"Path": "github.com/easyshell-org/easyshell/easyshell-agent", "Main": True, "GoMod": "/src/go.mod"}))
    print(json.dumps({"Path": "example.com/dependency", "Version": "v1.0.0", "GoMod": "/mod/go.mod"}))
    sys.exit(0)
if sys.argv[1:2] == ["version"]:
    print("go version go1.26.0 linux/amd64")
    sys.exit(0)
print("unexpected go invocation: " + " ".join(sys.argv[1:]), file=sys.stderr)
sys.exit(2)
"""


class ReachabilityReportTests(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.module = self.root / "agent"
        self.module.mkdir()
        (self.module / "go.mod").write_text(
            "module github.com/easyshell-org/easyshell/easyshell-agent\n\ngo 1.26.0\n\ntoolchain go1.26.0\n",
            encoding="utf-8",
        )
        self.govulncheck = self.root / "govulncheck"
        self.govulncheck.write_text(GOVULNCHECK, encoding="utf-8")
        self.govulncheck.chmod(0o755)
        self.go = self.root / "go"
        self.go.write_text(GO, encoding="utf-8")
        self.go.chmod(0o755)
        self.output = self.root / "report"

    def run_script(self, *extra: str, env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
        environment = {
            **os.environ,
            "FAKE_GOVULNCHECK": "findings",
            **(env or {}),
        }
        return subprocess.run(
            [
                sys.executable,
                str(SCRIPT),
                "--module-dir",
                str(self.module),
                "--output-dir",
                str(self.output),
                "--govulncheck",
                str(self.govulncheck),
                "--go",
                str(self.go),
                *extra,
            ],
            capture_output=True,
            text=True,
            check=False,
            env=environment,
        )

    def summary(self) -> dict:
        return json.loads((self.output / "summary.json").read_text(encoding="utf-8"))

    def test_reports_reachable_findings_and_fails_gate(self) -> None:
        result = self.run_script()
        self.assertEqual(result.returncode, 1, result.stderr)
        summary = self.summary()
        self.assertEqual(summary["status"], "vulnerable")
        self.assertEqual(summary["module"]["path"], "github.com/easyshell-org/easyshell/easyshell-agent")
        self.assertEqual(summary["govulncheck"]["exitCode"], 3)
        self.assertEqual(summary["govulncheck"]["findingCount"], 1)
        self.assertEqual(summary["govulncheck"]["findings"][0]["id"], "GO-2026-0001")
        self.assertEqual(
            summary["govulncheck"]["findings"][0]["traces"][0]["function"],
            "Reachable",
        )
        self.assertEqual(summary["modules"]["count"], 2)
        self.assertTrue((self.output / "govulncheck-raw.jsonl").is_file())
        self.assertTrue((self.output / "go-modules.json").is_file())
        self.assertTrue((self.output / "govulncheck-findings.json").is_file())
        self.assertTrue((self.output / "govulncheck-version.txt").is_file())
        self.assertTrue((self.output / "go-version.txt").is_file())

    def test_allow_findings_still_writes_the_report(self) -> None:
        result = self.run_script("--allow-findings")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.summary()["status"], "vulnerable")

    def test_clean_scan_exits_zero(self) -> None:
        result = self.run_script(env={"FAKE_GOVULNCHECK": "clean"})
        self.assertEqual(result.returncode, 0, result.stderr)
        summary = self.summary()
        self.assertEqual(summary["status"], "clean")
        self.assertEqual(summary["govulncheck"]["findingCount"], 0)
        self.assertEqual(
            json.loads((self.output / "govulncheck-findings.json").read_text(encoding="utf-8")),
            [],
        )

    def test_govulncheck_tool_failure_is_reported(self) -> None:
        result = self.run_script(env={"FAKE_GOVULNCHECK": "error"})
        self.assertEqual(result.returncode, 2)
        summary = self.summary()
        self.assertEqual(summary["status"], "error")
        self.assertIn("database load failed", summary["error"])

    def test_missing_go_mod_is_reported(self) -> None:
        (self.module / "go.mod").unlink()
        result = self.run_script()
        self.assertEqual(result.returncode, 2)
        summary = self.summary()
        self.assertEqual(summary["status"], "error")
        self.assertIn("go.mod not found", summary["error"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
