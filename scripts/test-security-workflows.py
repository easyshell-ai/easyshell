#!/usr/bin/env python3
"""Static checks for the security/release workflow contract.

These checks intentionally do not run Docker, Trivy, skopeo or GitHub Actions.
They lock the properties that make the release evidence trustworthy:

* every remote action is pinned to a full commit SHA;
* images are built once to an OCI archive, scanned, given an SBOM, and then
  that exact archive is pushed;
* the published registry digest is compared with the digest recorded in the
  evidence before the artifact is uploaded;
* the Agent reachability report is generated and uploaded;
* security.yml jobs keep read-only permissions.
"""
from __future__ import annotations

import re
import unittest
from pathlib import Path
from typing import Any, Iterator

import yaml

ROOT = Path(__file__).resolve().parent.parent
WORKFLOWS = ROOT / ".github" / "workflows"
PINNED_ACTION = re.compile(r"^[^@\s]+@[0-9a-f]{40}$")


class UniqueKeys(yaml.SafeLoader):
    pass


def mapping(loader: yaml.SafeLoader, node: yaml.MappingNode, deep: bool = False) -> dict[Any, Any]:
    result: dict[Any, Any] = {}
    for key_node, value_node in node.value:
        key = loader.construct_object(key_node, deep=deep)
        if key in result:
            raise ValueError(f"duplicate YAML key: {key}")
        result[key] = loader.construct_object(value_node, deep=deep)
    return result


UniqueKeys.add_constructor(yaml.resolver.BaseResolver.DEFAULT_MAPPING_TAG, mapping)


def load_workflow(name: str) -> dict[str, Any]:
    with (WORKFLOWS / name).open(encoding="utf-8") as handle:
        workflow = yaml.load(handle, Loader=UniqueKeys)
    if not isinstance(workflow, dict):
        raise AssertionError(f"{name} is not a YAML mapping")
    return workflow


def iter_values(node: Any, key: str) -> Iterator[Any]:
    if isinstance(node, dict):
        for node_key, value in node.items():
            if node_key == key:
                yield value
            yield from iter_values(value, key)
    elif isinstance(node, list):
        for value in node:
            yield from iter_values(value, key)


def named_step(steps: list[dict[str, Any]], name: str) -> dict[str, Any]:
    for step in steps:
        if step.get("name") == name:
            return step
    raise AssertionError(f"step not found: {name}")


def step_index(steps: list[dict[str, Any]], name: str) -> int:
    for index, step in enumerate(steps):
        if step.get("name") == name:
            return index
    raise AssertionError(f"step not found: {name}")


class SecurityWorkflowTests(unittest.TestCase):
    def setUp(self) -> None:
        self.publish = load_workflow("docker-publish.yml")
        self.security = load_workflow("security.yml")
        self.workflow_files = sorted(WORKFLOWS.glob("*.yml"))

    def test_all_actions_are_pinned_to_full_commit_sha(self) -> None:
        unpinned: list[str] = []
        for path in self.workflow_files:
            workflow = load_workflow(path.name)
            for value in iter_values(workflow, "uses"):
                if not isinstance(value, str) or not PINNED_ACTION.match(value):
                    unpinned.append(f"{path.name}: {value!r}")
        self.assertEqual(unpinned, [], "unpinned or malformed uses: entries")

    def test_build_only_is_scoped_to_dispatch_and_never_release_tags(self) -> None:
        on = self.publish.get("on") or self.publish.get(True)
        self.assertIn("build_only", on["workflow_dispatch"]["inputs"])
        for job in ("verify", "verify-code-worker"):
            self.assertIn("inputs.build_only", self.publish["jobs"][job]["if"])
        build = self.publish["jobs"]["build-and-push"]
        self.assertIn("always()", build["if"])
        self.assertIn("needs.verify.result == 'success'", build["if"])
        self.assertIn("inputs.build_only", build["if"])

    def test_release_binds_scan_and_sbom_to_published_digest(self) -> None:
        job = self.publish["jobs"]["build-and-push"]
        steps = job["steps"]
        self.assertIs(job["strategy"]["fail-fast"], False)

        archive = named_step(steps, "Build image archive for scanning")
        prepare = named_step(steps, "Prepare OCI layout for scanning")
        scan = named_step(steps, "Scan image before publishing")
        evidence = named_step(steps, "Generate image SBOM and digest-bound evidence")
        push = named_step(steps, "Push image")
        verify = named_step(steps, "Verify published image digest")
        upload = named_step(steps, "Upload image SBOM and security evidence")

        archive_with = archive["with"]
        self.assertIs(archive_with["push"], False)
        self.assertIn("type=oci", archive_with["outputs"])
        self.assertIn(".tar", archive_with["outputs"])
        self.assertIn("tar -xf", prepare["run"])
        self.assertIn("easyshell-${{ matrix.component }}-layout", prepare["run"])
        self.assertIn("index.json", prepare["run"])
        self.assertIs(archive_with["provenance"], False)
        self.assertIs(archive_with["sbom"], False)
        self.assertIn("SOURCE_DATE_EPOCH=", archive_with["build-args"])

        timestamp = named_step(steps, "Set reproducible build timestamp")
        self.assertIn("git log -1 --format=%ct", timestamp["run"])

        scan_run = scan["run"]
        self.assertIn("trivy image", scan_run)
        self.assertIn('--input "$RUNNER_TEMP/easyshell-${{ matrix.component }}-layout"', scan_run)
        self.assertIn("--format json", scan_run)
        self.assertIn("--exit-code 1", scan_run)
        self.assertIn("security-scan-${{ matrix.component }}.json", scan_run)

        evidence_run = evidence["run"]
        self.assertIn("scripts/image-security-evidence.py", evidence_run)
        self.assertIn('--archive "$RUNNER_TEMP/easyshell-${{ matrix.component }}-layout"', evidence_run)
        self.assertIn("generate", evidence_run)
        self.assertIn("--archive", evidence_run)
        self.assertIn("--platforms", evidence_run)
        self.assertIn("--image-digest", evidence_run)
        self.assertIn("steps.build-archive.outputs.digest", evidence_run)
        self.assertIn("--scan-report", evidence_run)
        self.assertIn("--output-dir", evidence_run)

        push_with = push["with"]
        self.assertTrue(push["uses"].startswith("docker/build-push-action@"))
        self.assertIs(push_with["push"], True)
        self.assertIs(push_with["oci-mediatypes"], True)
        self.assertIs(push_with["provenance"], False)
        self.assertIs(push_with["sbom"], False)
        self.assertIn("SOURCE_DATE_EPOCH=", push_with["build-args"])
        self.assertNotIn("outputs", push_with)

        verify_run = verify["run"]
        self.assertIn("scripts/image-security-evidence.py", verify_run)
        self.assertIn("verify", verify_run)
        self.assertIn("skopeo inspect", verify_run)
        self.assertIn("$PUSHED_DIGEST", verify_run)
        self.assertIn("--tag-digest", verify_run)
        self.assertIn("steps.push.outputs.digest", verify["env"]["PUSHED_DIGEST"])

        upload_with = upload["with"]
        self.assertIn("security-evidence-${{ matrix.component }}", upload_with["name"])
        self.assertIn("security-evidence", upload_with["path"])

        order = [step_index(steps, step["name"]) for step in (archive, scan, evidence, push, verify, upload)]
        self.assertEqual(order, sorted(order), "release steps are not ordered scan-before-push")
        self.assertEqual(len(order), len(set(order)))

        # Only the scanned archive may be built before the gate; the pushed
        # image is rebuilt but must resolve to the same digest afterwards.
        pushed_steps = [
            step.get("name")
            for step in steps
            if (step.get("with") or {}).get("push") is True
        ]
        self.assertEqual(pushed_steps, ["Push image"])

    def test_agent_reachability_report_is_generated_and_uploaded(self) -> None:
        job = self.security["jobs"]["go-vulnerabilities"]
        steps = job["steps"]
        report = named_step(steps, "Generate Agent reachability report")
        self.assertIn("scripts/agent-reachability-report.py", report["run"])
        self.assertIn("--output-dir", report["run"])

        upload = next(
            step
            for step in steps
            if step.get("uses", "").startswith("actions/upload-artifact@")
        )
        self.assertEqual(upload.get("if"), "always()")
        self.assertIn("agent-reachability", upload["with"]["path"])
        self.assertGreaterEqual(upload["with"]["retention-days"], 30)

    def test_static_checks_are_wired_into_security_workflow(self) -> None:
        static_job = self.security["jobs"]["workflow-static-checks"]
        run_text = "\n".join(step.get("run", "") for step in static_job["steps"])
        for script in (
            "scripts/test-security-workflows.py",
            "scripts/test-image-security-evidence.py",
            "scripts/test-agent-reachability-report.py",
        ):
            self.assertIn(script, run_text)

    def test_security_jobs_keep_read_only_permissions(self) -> None:
        top_level = self.security.get("permissions")
        self.assertEqual(top_level, {"contents": "read"})
        for job_name, job in self.security["jobs"].items():
            permissions = job.get("permissions")
            if permissions is None:
                continue
            self.assertEqual(
                permissions,
                {"contents": "read"},
                f"{job_name} must keep minimal read-only permissions",
            )


if __name__ == "__main__":
    unittest.main(verbosity=2)
