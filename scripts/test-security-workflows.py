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

    def test_only_new_tag_workflow_has_publication_paths(self) -> None:
        on = self.publish.get("on") or self.publish.get(True)
        self.assertEqual(set(on), {"push", "workflow_dispatch"})
        jobs = self.publish["jobs"]
        self.assertEqual(self.publish["permissions"], {"contents": "read"})
        for name in ("prepare", "build-images", "verify", "verify-code-worker", "verify-compose"):
            self.assertEqual(jobs[name].get("permissions", self.publish["permissions"]), {"contents": "read"})
            self.assertNotIn("secrets.", str(jobs[name]))
            self.assertNotIn("docker/login-action", str(jobs[name]))
        for name in ("verify", "verify-code-worker"):
            self.assertEqual(jobs[name]["if"], "needs.prepare.outputs.mode != 'build-only'")
        self.assertEqual(set(jobs["verify-compose"]["needs"]), {"prepare", "build-images", "verify", "verify-code-worker"})
        self.assertEqual(set(jobs["publish"]["needs"]), {"prepare", "verify-compose"})
        self.assertIn("needs.prepare.outputs.mode == 'release'", jobs["publish"]["if"])
        self.assertIn("needs.prepare.outputs.mode == 'repair'", jobs["publish"]["if"])
        self.assertIn("github.event_name == 'workflow_dispatch'", jobs["publish"]["if"])
        self.assertEqual(jobs["deploy-bundle"]["needs"], ["prepare", "publish"])
        self.assertIn("needs.prepare.outputs.mode == 'repair'", jobs["deploy-bundle"]["if"])
        self.assertIn("repair_confirmation", on["workflow_dispatch"]["inputs"])
        self.assertIn("repair_release", on["workflow_dispatch"]["inputs"])
        for name in ("promote-release-tags.yml", "refresh-app.yml", "refresh-sandbox.yml"):
            self.assertFalse((WORKFLOWS / name).exists())
        for gate in ("verify-compose", "publish", "deploy-bundle"):
            self.assertNotIn("always()", jobs[gate].get("if", ""))

    def test_chat_correctness_is_explicit_and_required(self) -> None:
        steps = self.publish["jobs"]["verify"]["steps"]
        correctness = named_step(steps, "Verify chat browser correctness")
        self.assertIn("playwright test --config playwright.chat-correctness.config.ts", correctness["run"])
        self.assertIn("set -euo pipefail", correctness["run"])
        gate = named_step(steps, "Fail if any verification gate failed")
        self.assertIn(f'steps.{correctness["id"]}.outcome }}' + '}" != "success"', gate["run"])

    def test_release_binds_scan_and_sbom_to_published_digest(self) -> None:
        job = self.publish["jobs"]["build-images"]
        steps = job["steps"]
        self.assertIs(job["strategy"]["fail-fast"], False)

        archive = named_step(steps, "Build image archive")
        install_scanner = named_step(steps, "Install Trivy")
        evidence = named_step(steps, "Scan exact manifests and generate digest-bound evidence")
        upload = named_step(steps, "Upload OCI archive and available evidence")

        archive_with = archive["with"]
        self.assertIs(archive_with["push"], False)
        self.assertIn("type=oci", archive_with["outputs"])
        self.assertIn(".tar", archive_with["outputs"])
        self.assertIs(archive_with["provenance"], False)
        self.assertIs(archive_with["sbom"], False)
        self.assertIn("SOURCE_DATE_EPOCH=", archive_with["build-args"])

        timestamp = named_step(steps, "Set reproducible build timestamp")
        self.assertIn("git log -1 --format=%ct", timestamp["run"])

        evidence_run = evidence["run"]
        self.assertIn("scripts/image-security-evidence.py", evidence_run)
        self.assertIn('--archive "$RUNNER_TEMP/image-${{ matrix.component }}/image.tar"', evidence_run)
        self.assertIn("generate", evidence_run)
        self.assertIn("--archive", evidence_run)
        self.assertIn("--platforms", evidence_run)
        self.assertIn("--image-digest", evidence_run)
        self.assertIn("steps.build-archive.outputs.digest", evidence_run)
        self.assertIn("--scan-platform linux/amd64", evidence_run)
        self.assertNotIn("--scan-report", evidence_run)
        self.assertIn("--output-dir", evidence_run)

        upload_with = upload["with"]
        self.assertEqual(upload_with["name"], "image-${{ matrix.component }}")
        self.assertIn("image-${{ matrix.component }}", upload_with["path"])
        for step in (install_scanner, evidence):
            self.assertEqual(step["if"], "needs.prepare.outputs.mode != 'build-only'")

        order = [step_index(steps, step["name"]) for step in (archive, install_scanner, evidence, upload)]
        self.assertEqual(order, sorted(order), "release steps are not ordered scan-before-upload")
        self.assertEqual(len(order), len(set(order)))

        self.assertNotIn("cache-to", archive_with)
        for name in ("verify-compose", "publish"):
            self.assertNotIn("docker/build-push-action", str(self.publish["jobs"][name]))
        verify_compose = named_step(self.publish["jobs"]["verify-compose"]["steps"],
                                    "Verify fresh installs and upgrades from 2.0.3 and 2.0.5")
        self.assertIn("scripts/verify-release-compose.py", verify_compose["run"])
        publish = named_step(self.publish["jobs"]["publish"]["steps"], "Publish and verify registry digests")
        self.assertIn("scripts/release-images.py publish", publish["run"])
        for step in (verify_compose, publish):
            self.assertIn("verified-release-set.json", step["run"])

        bundle = self.publish["jobs"]["deploy-bundle"]
        self.assertEqual(bundle["environment"], self.publish["jobs"]["publish"]["environment"])
        finalize = named_step(bundle["steps"], "Publish deployment bundle to the GitHub release")
        self.assertIn("scripts/release-images.py publish-bundle", finalize["run"])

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
