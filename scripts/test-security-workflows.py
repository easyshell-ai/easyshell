#!/usr/bin/env python3
"""Static checks for the security/release workflow contract.

These checks intentionally do not run Docker, Trivy, skopeo or GitHub Actions.
They lock the properties that make the release evidence trustworthy:

* every remote action is pinned to a full commit SHA;
* independent Server, Web and Agent checks must all pass before Compose;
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
COMPONENT_GATES = {"verify-server": "server", "verify": "web", "verify-agent": "agent"}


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


def shell_lines(step: dict[str, Any]) -> list[str]:
    """Join shell continuations so a commented-out or softened command cannot match a whole line."""
    return [line.strip() for line in re.sub(r"\\\n[ \t]*", "", step["run"]).splitlines() if line.strip()]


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
        verification = (*COMPONENT_GATES, "verify-code-worker")
        for name in ("prepare", "build-images", *verification, "verify-compose", "verify-release-set"):
            self.assertEqual(jobs[name].get("permissions", self.publish["permissions"]), {"contents": "read"})
            self.assertNotIn("secrets.", str(jobs[name]))
            self.assertNotIn("docker/login-action", str(jobs[name]))
            self.assertNotIn("continue-on-error", jobs[name])
        for name in verification:
            self.assertEqual(jobs[name]["needs"], "prepare")
            self.assertEqual(jobs[name]["if"], "needs.prepare.outputs.mode != 'build-only'")
        self.assertEqual(set(jobs["verify-compose"]["needs"]), {"prepare", "build-images", *verification})
        self.assertEqual(set(jobs["verify-release-set"]["needs"]), {"prepare", "verify-compose"})
        for name in ("verify-compose", "verify-release-set"):
            self.assertNotIn("if", jobs[name], "require the default success() check on every dependency")
        self.assertEqual(set(jobs["publish"]["needs"]), {"prepare", "verify-release-set"})
        repair = "(github.event_name == 'workflow_dispatch' && needs.prepare.outputs.mode == 'repair')"
        self.assertEqual(jobs["publish"]["if"],
                         "(github.event_name == 'push' && github.ref_type == 'tag' && "
                         "needs.prepare.outputs.mode == 'release') || " + repair)
        self.assertEqual(jobs["deploy-bundle"]["needs"], ["prepare", "publish"])
        self.assertEqual(jobs["deploy-bundle"]["if"],
                         "(github.event_name == 'push' && github.ref_type == 'tag') || " + repair)
        self.assertIn("repair_confirmation", on["workflow_dispatch"]["inputs"])
        self.assertIn("repair_release", on["workflow_dispatch"]["inputs"])
        for name in ("promote-release-tags.yml", "refresh-app.yml", "refresh-sandbox.yml"):
            self.assertFalse((WORKFLOWS / name).exists())
        for gate in ("verify-compose", "verify-release-set", "publish", "deploy-bundle"):
            self.assertNotIn("always()", jobs[gate].get("if", ""))

    def test_component_gates_have_independent_runners_and_setup(self) -> None:
        toolchains = {
            "server": ("java", {"distribution": "temurin", "java-version": "17"}),
            "web": ("node", {"node-version": 22, "cache": "npm",
                             "cache-dependency-path": "easyshell-web/package-lock.json"}),
            "agent": ("go", {"go-version-file": "easyshell-agent/go.mod",
                             "cache-dependency-path": "easyshell-agent/go.sum"}),
        }
        for name, component in COMPONENT_GATES.items():
            with self.subTest(job=name):
                job = self.publish["jobs"][name]
                self.assertEqual(job["runs-on"], "ubuntu-24.04")
                steps = job["steps"]
                # A retry must not rerun another component's suite in this job.
                self.assertEqual({step["working-directory"] for step in steps if "working-directory" in step},
                                 {f"easyshell-{component}"})
                setup = steps[:step_index(steps, f"Verify {component}")]
                tool, options = toolchains[component]
                self.assertTrue(setup[0]["uses"].startswith("actions/checkout@"))
                self.assertIs(setup[0]["with"]["persist-credentials"], False)
                self.assertTrue(setup[1]["uses"].startswith(f"actions/setup-{tool}@"))
                self.assertEqual(setup[1]["with"], options)
                if component in ("server", "web"):
                    fonts = named_step(setup, "Install CJK fonts")
                    self.assertEqual(fonts["run"], "bash .github/scripts/install-cjk-fonts.sh")
                for step in setup:
                    self.assertNotIn("if", step)
                    self.assertNotIn("continue-on-error", step)

    def test_component_gate_commands_are_mandatory(self) -> None:
        jobs = self.publish["jobs"]
        server = named_step(jobs["verify-server"]["steps"], "Verify server")
        self.assertEqual(server["env"]["GRADLE_USER_HOME"], "${{ runner.temp }}/gradle-home")
        commands = {
            "server": ["./gradlew clean compileJava compileTestJava test --no-daemon --max-workers=1 --rerun-tasks"],
            "web": ["{", "npm ci", "npm run lint", "npx tsc -b", "npm test", "npm run build", "}"],
            "agent": ["{", "go build ./...", "go vet ./...", 'test -z "$(gofmt -l .)"', "go test ./...", "}"],
        }
        for name, component in COMPONENT_GATES.items():
            with self.subTest(job=name):
                steps = jobs[name]["steps"]
                verify = named_step(steps, f"Verify {component}")
                self.assertEqual(verify["id"], f"verify-{component}")
                self.assertEqual(verify["working-directory"], f"easyshell-{component}")
                self.assertNotIn("if", verify)
                if component != "web":
                    self.assertNotIn("continue-on-error", verify)
                expected = ["set -euo pipefail", 'mkdir -p "$RUNNER_TEMP/easyshell-ci-reports"', *commands[component]]
                expected[-1] += f' 2>&1 | tee "$RUNNER_TEMP/easyshell-ci-reports/{component}.log"'
                self.assertEqual(shell_lines(verify)[:len(expected)], expected)

    def test_chat_correctness_is_explicit_and_required(self) -> None:
        steps = self.publish["jobs"]["verify"]["steps"]
        web = named_step(steps, "Verify web")
        browsers = named_step(steps, "Install Playwright browsers")
        self.assertEqual(browsers["id"], "install-browsers")
        self.assertEqual(browsers["if"], "steps.verify-web.outcome == 'success'")
        self.assertEqual(browsers["run"], "npx --no-install playwright install --with-deps chromium firefox webkit")
        visual = named_step(steps, "Verify web visual")
        self.assertEqual(visual["id"], "verify-web-visual")
        self.assertEqual(visual["run"], "npm run test:visual")
        correctness = named_step(steps, "Verify chat browser correctness")
        self.assertEqual(correctness["id"], "verify-chat-correctness")
        self.assertEqual(shell_lines(correctness), [
            "set -euo pipefail",
            "npx --no-install playwright test --config playwright.chat-correctness.config.ts "
            '2>&1 | tee "$RUNNER_TEMP/easyshell-ci-reports/chat-correctness.log"',
        ])
        for step in (visual, correctness):
            self.assertEqual(step["if"], "steps.install-browsers.outcome == 'success'")
        checks = (web, browsers, visual, correctness)
        for step in checks:
            self.assertEqual(step["working-directory"], "easyshell-web")
            self.assertIs(step["continue-on-error"], True)
        gate = named_step(steps, "Fail if any verification gate failed")
        self.assertEqual(gate["if"], "always()")
        self.assertNotIn("continue-on-error", gate)
        failures = " || ".join('"${{ steps.' + step["id"] + '.outcome }}" != "success"' for step in checks)
        lines = shell_lines(gate)
        self.assertEqual(lines[:2], ["set -euo pipefail", f"if [[ {failures} ]]; then"])
        self.assertIn("exit 1", lines[2:lines.index("fi")])
        order = [steps.index(step) for step in (*checks, named_step(steps, "Archive verification reports"), gate)]
        self.assertEqual(order, sorted(order))

    def test_component_reports_are_required_and_preserved_across_attempts(self) -> None:
        extra_paths = {
            "server": ["easyshell-server/build/test-results/test/", "easyshell-server/build/reports/tests/test/"],
            "web": ["easyshell-web/playwright-report/", "easyshell-web/test-results/"],
            "agent": [],
        }
        for name, component in COMPONENT_GATES.items():
            with self.subTest(job=name):
                steps = self.publish["jobs"][name]["steps"]
                verify = named_step(steps, f"Verify {component}")
                upload = named_step(steps, "Archive verification reports")
                self.assertLess(steps.index(verify), steps.index(upload))
                self.assertEqual(upload["if"], "always()")
                self.assertNotIn("continue-on-error", upload)
                self.assertTrue(upload["uses"].startswith("actions/upload-artifact@"))
                options = upload["with"]
                self.assertEqual(options["name"],
                                 f"release-verification-reports-{component}-" + "${{ github.run_attempt }}")
                self.assertNotIn("overwrite", options)
                self.assertEqual(options["if-no-files-found"], "error")
                self.assertGreaterEqual(options["retention-days"], 14)
                self.assertEqual(options["path"].splitlines(), [
                    "${{ runner.temp }}/easyshell-ci-reports/", *extra_paths[component],
                ])
                gate = named_step(steps, "Fail if any verification gate failed") if component == "web" else verify
                lines = shell_lines(gate)
                self.assertIn(f'test -s "$RUNNER_TEMP/easyshell-ci-reports/{component}.log"', lines)
                if component == "server":
                    self.assertIn("compgen -G 'build/test-results/test/TEST-*.xml' > /dev/null", lines)
                    self.assertIn("test -s build/reports/tests/test/index.html", lines)
                if component == "web":
                    self.assertIs(options["include-hidden-files"], True)
                    self.assertIn('test -s "$RUNNER_TEMP/easyshell-ci-reports/chat-correctness.log"', lines)
                    self.assertIn("test -s easyshell-web/playwright-report/index.html", lines)
                    self.assertIn("test -s easyshell-web/test-results/.last-run.json", lines)
                    self.assertIn("test -s easyshell-web/test-results/chat-correctness/.last-run.json", lines)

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
        for name in ("verify-compose", "verify-release-set", "publish"):
            self.assertNotIn("docker/build-push-action", str(self.publish["jobs"][name]))
        merge = named_step(self.publish["jobs"]["verify-release-set"]["steps"],
                           "Verify both platforms tested the same release set")
        self.assertIn("scripts/release-images.py merge-compose-proofs", merge["run"])
        publish = named_step(self.publish["jobs"]["publish"]["steps"], "Publish and verify registry digests")
        self.assertIn("scripts/release-images.py publish", publish["run"])
        for step in (merge, publish):
            self.assertIn("verified-release-set.json", step["run"])

        bundle = self.publish["jobs"]["deploy-bundle"]
        self.assertEqual(bundle["environment"], self.publish["jobs"]["publish"]["environment"])
        steps = bundle["steps"]
        smoke_name = "Verify the packaged installer and ownership lifecycle"
        smoke = named_step(steps, smoke_name)
        self.assertIn('bash .github/scripts/verify-installer-bundle.sh "$RUNNER_TEMP" "$VERSION"', smoke["run"])
        self.assertEqual(smoke["env"]["VERSION"], "${{ needs.prepare.outputs.version }}")
        self.assertNotIn("if", smoke)
        self.assertNotIn("continue-on-error", smoke)
        self.assertLess(step_index(steps, "Package release assets"), step_index(steps, smoke_name))
        for name in ("Upload deployment bundle", "Publish deployment bundle to the GitHub release"):
            self.assertLess(step_index(steps, smoke_name), step_index(steps, name))
            self.assertNotIn("if", named_step(steps, name))
        finalize = named_step(bundle["steps"], "Publish deployment bundle to the GitHub release")
        self.assertIn("scripts/release-images.py publish-bundle", finalize["run"])

    def test_compose_runs_natively_and_only_publishes_a_combined_proof(self) -> None:
        jobs = self.publish["jobs"]
        compose = jobs["verify-compose"]
        self.assertEqual(compose["runs-on"], "${{ matrix.runner }}")
        self.assertEqual(compose["strategy"]["matrix"]["include"], [
            {"arch": "amd64", "runner": "ubuntu-24.04"},
            {"arch": "arm64", "runner": "ubuntu-24.04-arm"},
        ])

        steps = compose["steps"]
        qemu = named_step(steps, "Enable AMD64 emulation for Lite Sandbox on ARM64")
        self.assertEqual(qemu["if"], "matrix.arch == 'arm64'")
        self.assertEqual(qemu["with"]["platforms"], "amd64")
        verify = named_step(steps, "Verify fresh installs and upgrades from pinned releases")
        self.assertEqual(verify["env"]["COMPOSE_ARCH"], "${{ matrix.arch }}")
        self.assertIn('scripts/verify-release-compose.py "$RUNNER_TEMP/release-images"', verify["run"])
        self.assertIn('--arch "$COMPOSE_ARCH"', verify["run"])

        def artifact_options(job, action):
            return [step["with"] for step in jobs[job]["steps"]
                    if step.get("uses", "").startswith(f"actions/{action}-artifact@")]

        self.assertEqual([opts["pattern"] for opts in artifact_options("verify-compose", "download")], ["image-*"])
        self.assertEqual([opts["name"] for opts in artifact_options("verify-compose", "upload")],
                         ["compose-proof-${{ matrix.arch }}"])
        self.assertEqual([opts["pattern"] for opts in artifact_options("verify-release-set", "download")],
                         ["compose-proof-*"])
        self.assertEqual([opts["name"] for opts in artifact_options("verify-release-set", "upload")],
                         ["verified-release-set"])
        for job in ("publish", "deploy-bundle"):
            with self.subTest(job=job):
                self.assertEqual([opts["name"] for opts in artifact_options(job, "download") if "name" in opts],
                                 ["verified-release-set"])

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
        delivery = named_step(self.publish["jobs"]["verify-code-worker"]["steps"],
                              "Verify image delivery configuration and upgrade failure paths")
        self.assertNotIn("if", delivery)
        self.assertNotIn("continue-on-error", delivery)
        self.assertIn("python3 -B scripts/test-security-workflows.py", shell_lines(delivery))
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
