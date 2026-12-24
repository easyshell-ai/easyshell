"""Exercise admission, evidence binding, publication order and Compose isolation without Docker."""

import copy
from contextlib import redirect_stdout
import hashlib
import importlib
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch


release = importlib.import_module("release-images")
compose = importlib.import_module("verify-release-compose")
ENV = {
    "GITHUB_EVENT_NAME": "push",
    "GITHUB_REF": "refs/tags/v2.0.4",
    "GITHUB_REPOSITORY": release.CANONICAL_REPO,
    "GITHUB_SHA": "a" * 40,
    "GITHUB_RUN_ID": "100",
    "RELEASE_VERSION": "2.0.4",
}
EVENT = {"ref": ENV["GITHUB_REF"], "created": True, "deleted": False, "forced": False}


class AdmissionTest(unittest.TestCase):
    def test_manual_cannot_publish_from_any_ref_even_using_a_release_version(self):
        for ref in (ENV["GITHUB_REF"], "refs/heads/main", "refs/heads/custom"):
            for flag, lane in (("true", "build-only"), ("false", "candidate")):
                with self.subTest(ref=ref, flag=flag):
                    env = dict(ENV, GITHUB_REF=ref, GITHUB_EVENT_NAME="workflow_dispatch",
                               BUILD_ONLY=flag, CANDIDATE_VERSION="v2.0.4")
                    self.assertEqual(release.mode(env, EVENT), (lane, "2.0.4"))

    def test_only_new_canonical_fixed_version_tag_can_publish(self):
        self.assertEqual(release.mode(ENV, EVENT), ("release", "2.0.4"))
        for ref in ("refs/heads/main", "refs/tags/v2.0", "refs/tags/vlatest", "refs/tags/v2.0.4-rc.1"):
            with self.subTest(ref=ref), self.assertRaises(ValueError):
                release.mode(dict(ENV, GITHUB_REF=ref), dict(EVENT, ref=ref))
        for change in ({"created": False}, {"forced": True}, {"deleted": True}, {"ref": "refs/heads/main"}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                release.mode(ENV, dict(EVENT, **change))
        with self.assertRaises(ValueError):
            release.mode(dict(ENV, GITHUB_REPOSITORY="fork/easyshell"), EVENT)

    def test_repair_requires_canonical_main_and_exact_replacement_confirmation(self):
        env = dict(ENV, GITHUB_EVENT_NAME="workflow_dispatch", GITHUB_REF="refs/heads/main",
                   REPAIR_RELEASE="true", REPAIR_CONFIRMATION="REPLACE v2.0.5", CANDIDATE_VERSION="2.0.5")
        self.assertEqual(release.mode(env, EVENT), ("repair", "2.0.5"))
        self.assertEqual(release.mode(dict(env, REPAIR_RELEASE="false"), EVENT), ("candidate", "2.0.5"))
        for changes in (
                {"GITHUB_REPOSITORY": "fork/easyshell"},
                {"GITHUB_REF": "refs/heads/feature"},
                {"REPAIR_CONFIRMATION": "REPLACE v2.0.4"},
                {"CANDIDATE_VERSION": "2.0.5-rc.1", "REPAIR_CONFIRMATION": "REPLACE v2.0.5-rc.1"},
        ):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                release.mode(dict(env, **changes), EVENT)

    def test_repair_publish_commands_require_the_exact_confirmation_too(self):
        with patch.dict(release.os.environ, {
            "GITHUB_EVENT_NAME": "workflow_dispatch",
            "GITHUB_REPOSITORY": release.CANONICAL_REPO,
            "GITHUB_REF": "refs/heads/main",
            "REPAIR_RELEASE": "true",
            "REPAIR_CONFIRMATION": "REPLACE v2.0.4",
            "CANDIDATE_VERSION": "2.0.4",
        }):
            self.assertEqual(release.repair_version(), "2.0.4")
            with patch.dict(release.os.environ, {"REPAIR_CONFIRMATION": "REPLACE v2.0.5"}), \
                    self.assertRaisesRegex(ValueError, "explicit dispatch"):
                release.repair_version()


class PublicationTest(unittest.TestCase):
    def setUp(self):
        temp = self.enterContext(tempfile.TemporaryDirectory())
        path = Path(temp)
        self.root = path / "images"
        self.proof = path / "verified-release-set.json"
        event = path / "event.json"
        event.write_text(json.dumps(EVENT))
        self.enterContext(patch.dict(release.os.environ, dict(ENV, GITHUB_EVENT_PATH=str(event))))
        evidence = importlib.import_module("image-security-evidence")
        for index, (name, platforms) in enumerate(release.COMPONENTS.items(), start=1):
            directory = self.root / f"image-{name}"
            evidence_dir = directory / "security-evidence" / "test"
            evidence_dir.mkdir(parents=True)
            archive = name.encode()
            (directory / "image.tar").write_bytes(archive)
            digest = "sha256:" + str(index) * 64
            sample = evidence_dir / "sample.json"
            sample.write_bytes(b"{}")
            file_record = evidence.file_record(sample, evidence_dir)
            document = {
                "schema": evidence.SCHEMA,
                "component": name,
                "imageDigest": digest,
                "source": release.source(),
                "platforms": {platform: {"manifestDigest": digest, "sbom": file_record} for platform in platforms},
                "archive": {"sha256": "sha256:" + hashlib.sha256(archive).hexdigest()},
                "scan": {**file_record, "platform": "linux/amd64", "manifestDigest": digest},
            }
            (evidence_dir / "evidence.json").write_text(json.dumps(document))
        self.build, self.records = release.load_images(self.root, ENV["RELEASE_VERSION"])
        self.proof.write_text(json.dumps(self.build))
        self.enterContext(patch.object(release, "assert_current_tag"))
        self.registry = {}
        self.operations = []
        self.enterContext(patch.object(release, "registry_digest", side_effect=self.inspect))
        self.copy = self.enterContext(patch.object(release, "copy", side_effect=self.transfer))

    def inspect(self, ref, **kwargs):
        self.operations.append(("inspect", ref, kwargs))
        return self.registry.get(ref)

    def transfer(self, source, target):
        self.operations.append(("copy", target, source))
        self.assertTrue(source.startswith("oci-archive:"))
        component = Path(source.removeprefix("oci-archive:")).parent.name.removeprefix("image-")
        self.registry[target] = self.build["images"][component]["digest"]

    def test_only_fixed_version_tags_are_written_and_verified(self):
        with redirect_stdout(io.StringIO()):
            release.publish(self.root, self.proof)
        self.assertEqual(sum(op == "inspect" and not flags for op, _, flags in self.operations), 6)
        self.assertEqual(len(self.registry), 6)
        self.assertTrue(all(tag.endswith(":2.0.4") for tag in self.registry))
        for _, evidence in self.records.values():
            self.assertTrue(json.loads(evidence.read_text())["digestVerified"])

    def test_matching_native_receipts_produce_a_single_publishable_proof(self):
        receipts = self.root.parent / "compose-proofs"
        for arch in ("amd64", "arm64"):
            directory = receipts / f"compose-proof-{arch}"
            directory.mkdir(parents=True)
            (directory / "compose-proof.json").write_text(json.dumps({
                "platform": f"linux/{arch}", "releaseSet": self.build,
            }))
        self.proof.unlink()
        release.merge_compose_proofs(receipts, self.proof, ENV["RELEASE_VERSION"])
        self.assertEqual(json.loads(self.proof.read_text()), self.build)
        with redirect_stdout(io.StringIO()):
            release.publish(self.root, self.proof)
        self.assertEqual(len(self.registry), 6)

    def test_missing_wrong_platform_stale_or_different_receipt_cannot_produce_proof(self):
        receipts = self.root.parent / "compose-proofs"
        amd64 = receipts / "compose-proof-amd64" / "compose-proof.json"
        arm64 = receipts / "compose-proof-arm64" / "compose-proof.json"
        amd64.parent.mkdir(parents=True)
        arm64.parent.mkdir()
        amd64.write_text(json.dumps({"platform": "linux/amd64", "releaseSet": self.build}))
        self.proof.unlink()
        with self.assertRaises(FileNotFoundError):
            release.merge_compose_proofs(receipts, self.proof, ENV["RELEASE_VERSION"])
        stale = copy.deepcopy(self.build)
        stale["source"]["workflowRunId"] = "99"
        different = copy.deepcopy(self.build)
        different["images"]["web"]["digest"] = "sha256:" + "f" * 64
        for platform, proof, error in (
            ("linux/amd64", self.build, "incorrect platform"),
            ("linux/arm64", stale, "current release run"),
            ("linux/arm64", different, "same release set"),
        ):
            with self.subTest(error=error):
                arm64.write_text(json.dumps({"platform": platform, "releaseSet": proof}))
                with self.assertRaisesRegex(ValueError, error):
                    release.merge_compose_proofs(receipts, self.proof, ENV["RELEASE_VERSION"])
                self.assertFalse(self.proof.exists())

    def test_existing_version_conflict_checks_whole_set_before_any_write(self):
        self.registry[release.HUB + "code-sandbox:2.0.4"] = "sha256:" + "0" * 64
        with self.assertRaisesRegex(ValueError, "refusing to overwrite"):
            release.publish(self.root, self.proof)
        self.assertEqual(len(self.operations), 6)
        self.copy.assert_not_called()

    def test_incomplete_or_different_artifact_cannot_publish(self):
        wrong_proof = copy.deepcopy(self.build)
        wrong_proof["images"]["web"]["digest"] = "sha256:" + "0" * 64
        self.proof.write_text(json.dumps(wrong_proof))
        with self.assertRaisesRegex(ValueError, "same-run Compose-verified"):
            release.publish(self.root, self.proof)
        self.records["server"][0].write_bytes(b"different archive")
        with self.assertRaisesRegex(ValueError, "incorrect source, archive or evidence"):
            release.publish(self.root, self.proof)
        (self.root / "extra-artifact").mkdir()
        with self.assertRaisesRegex(ValueError, "unexpected OCI artifact set"):
            release.publish(self.root, self.proof)
        self.assertEqual(self.operations, [])

    def test_tampered_scan_or_sbom_cannot_publish(self):
        _, evidence = self.records["server"]
        evidence.with_name("sample.json").write_bytes(b"tampered")
        with self.assertRaisesRegex(release.security_evidence.EvidenceError, "hash mismatch"):
            release.publish(self.root, self.proof)
        self.assertEqual(self.operations, [])

    def test_bad_fixed_digest_fails_before_verifying_any_evidence(self):
        def broken_copy(source, target):
            self.transfer(source, target)
            self.registry[target] = "sha256:" + "0" * 64

        self.copy.side_effect = broken_copy
        with self.assertRaisesRegex(ValueError, "fixed tag verification failed"):
            release.publish(self.root, self.proof)
        for _, evidence in self.records.values():
            self.assertNotIn("digestVerified", json.loads(evidence.read_text()))

    def test_digest_identical_fixed_tags_resume_without_writing_them_again(self):
        for component, values in self.build["images"].items():
            for namespace in (release.GHCR, release.HUB):
                self.registry[f"{namespace}{component}:2.0.4"] = values["digest"]
        with redirect_stdout(io.StringIO()):
            release.publish(self.root, self.proof)
        self.copy.assert_not_called()

    def test_repair_mode_replaces_only_images_with_a_verified_new_digest(self):
        event = Path(self.proof.parent / "event.json")
        event.write_text(json.dumps(EVENT))
        repair_env = dict(ENV, GITHUB_EVENT_NAME="workflow_dispatch", GITHUB_REF="refs/heads/main",
                          GITHUB_REPOSITORY=release.CANONICAL_REPO,
                          GITHUB_EVENT_PATH=str(event), GITHUB_RUN_ID="repair-200", REPAIR_RELEASE="true",
                          REPAIR_CONFIRMATION="REPLACE v2.0.4", CANDIDATE_VERSION="2.0.4")
        self.enterContext(patch.dict(release.os.environ, repair_env))
        self.refresh_repair_evidence()
        for component, repos in {name: (release.GHCR + name, release.HUB + name)
                                 for name in release.COMPONENTS}.items():
            for repo in repos:
                self.registry[f"{repo}:2.0.4"] = "sha256:" + "f" * 64
        self.enterContext(patch.object(release, "assert_repair_commit_on_main"))

        with redirect_stdout(io.StringIO()):
            release.publish(self.root, self.proof, replace_existing=True)

        self.assertEqual(self.copy.call_count, len(release.COMPONENTS) * 2)
        self.assertTrue(all(digest != "sha256:" + "f" * 64 for digest in self.registry.values()))

    def test_repair_mode_does_not_rewrite_already_matching_digest(self):
        event = Path(self.proof.parent / "event.json")
        event.write_text(json.dumps(EVENT))
        repair_env = dict(ENV, GITHUB_EVENT_NAME="workflow_dispatch", GITHUB_REF="refs/heads/main",
                          GITHUB_REPOSITORY=release.CANONICAL_REPO,
                          GITHUB_EVENT_PATH=str(event), GITHUB_RUN_ID="repair-201", REPAIR_RELEASE="true",
                          REPAIR_CONFIRMATION="REPLACE v2.0.4", CANDIDATE_VERSION="2.0.4")
        self.enterContext(patch.dict(release.os.environ, repair_env))
        self.refresh_repair_evidence()
        for component, values in self.build["images"].items():
            for namespace in (release.GHCR, release.HUB):
                self.registry[f"{namespace}{component}:2.0.4"] = values["digest"]
        self.enterContext(patch.object(release, "assert_repair_commit_on_main"))

        with redirect_stdout(io.StringIO()):
            release.publish(self.root, self.proof, replace_existing=True)

        self.copy.assert_not_called()

    def refresh_repair_evidence(self):
        for _, evidence_path in self.records.values():
            document = json.loads(evidence_path.read_text())
            document["source"] = release.source()
            evidence_path.write_text(json.dumps(document))
        self.build, self.records = release.load_images(self.root, "2.0.4")
        self.proof.write_text(json.dumps(self.build))


class BundleTest(unittest.TestCase):
    def setUp(self):
        self.directory = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.object(release, "release_version", return_value="2.0.4"))
        self.enterContext(patch.object(release, "assert_current_tag"))
        self.enterContext(patch.object(release, "gh", side_effect=self.github))
        self.assets = {}
        self.operations = []
        self.exists = False
        self.draft_reads = []
        self.draft = False
        self.bad_download = False
        self.upload_failure = None
        self.leave_placeholder = False
        self.starters = set()
        lines = []
        for name in release.BUNDLE_ASSETS[:-1]:
            (self.directory / name).write_text(name)
            lines.append(f"{hashlib.sha256(name.encode()).hexdigest()}  {name}\n")
        (self.directory / "SHA256SUMS").write_text("".join(lines))

    def github(self, *args):
        if args[0] == "api":
            if "--paginate" in args:
                if self.exists and self.draft_reads:
                    return self.draft_reads.pop(0)
                return b"1\n" if self.exists else b""
            if "DELETE" in args:
                self.assertTrue(self.draft)
                self.assertEqual(len(self.starters), 1)
                self.operations.append("delete-starter")
                name = self.starters.pop()
                self.assertTrue(args[-1].endswith(f"/assets/{release.BUNDLE_ASSETS.index(name) + 1}"))
                del self.assets[name]
                return b""
            self.assertTrue(args[-1].endswith("/releases/1"))
            self.operations.append("view")
            return json.dumps({"tag_name": "v2.0.4", "draft": self.draft, "prerelease": False,
                               "assets": [{"id": release.BUNDLE_ASSETS.index(name) + 1, "name": name,
                                           "state": "starter" if name in self.starters else "uploaded",
                                           "size": len(content)} for name, content in self.assets.items()]}).encode()
        command = args[1]
        self.operations.append(command)
        if command == "create":
            self.assertIn("--draft", args)
            self.exists = self.draft = True
        elif command == "upload":
            replacing_public = "--clobber" in args
            self.assertEqual(replacing_public, not self.draft)
            path = Path(args[-1])
            if self.upload_failure == path.name and not replacing_public:
                if self.leave_placeholder:
                    self.assets[path.name] = b""
                    self.starters.add(path.name)
                raise subprocess.CalledProcessError(1, args)
            self.assets[path.name] = path.read_bytes()
        elif command == "download":
            for name, content in self.assets.items():
                (Path(args[-1]) / name).write_bytes(content if not self.bad_download else b"wrong")
        elif command == "edit":
            self.assertIn("--draft=false", args)
            self.assertIn("--latest=false", args)
            self.draft = False

    def test_replace_bundle_updates_complete_public_release_and_verifies_download(self):
        self.prepare_repair_bundle_mode()
        self.exists = True
        self.draft = False
        self.assets = {name: (self.directory / name).read_bytes() for name in release.BUNDLE_ASSETS}
        self.enterContext(patch.object(release, "repair_version", return_value="2.0.4"))
        self.enterContext(patch.object(release, "assert_repair_commit_on_main"))

        with redirect_stdout(io.StringIO()):
            release.replace_bundle(self.directory)

        self.assertEqual(self.operations.count("upload"), len(release.BUNDLE_ASSETS))
        self.assertEqual(self.operations[-2:], ["view", "download"])
        self.assertFalse(self.draft)

    def test_replace_bundle_rejects_draft_release_before_any_upload(self):
        self.prepare_repair_bundle_mode()
        self.exists = True
        self.draft = True
        self.assets = {name: (self.directory / name).read_bytes() for name in release.BUNDLE_ASSETS}
        self.enterContext(patch.object(release, "repair_version", return_value="2.0.4"))
        self.enterContext(patch.object(release, "assert_repair_commit_on_main"))

        with self.assertRaisesRegex(ValueError, "complete expected asset set"):
            release.replace_bundle(self.directory)
        self.assertEqual(self.operations, ["view"])

    @patch.object(release.time, "sleep")
    def test_delayed_draft_visibility_never_repeats_creation(self, wait):
        self.draft_reads = [b"", b""]
        release.publish_bundle(self.directory)
        self.assertEqual(self.operations.count("create"), 1)
        self.assertEqual(self.operations[-1], "edit")
        self.assertFalse(self.draft)
        self.assertTrue(wait.called)

    @patch.object(release.time, "sleep")
    def test_ambiguous_draft_stops_before_upload_even_after_empty_read(self, wait):
        self.draft_reads = [b"", b"1\n2\n"]
        with self.assertRaisesRegex(ValueError, "unique GitHub release"):
            release.publish_bundle(self.directory)
        self.assertEqual(self.operations, ["create"])
        wait.assert_called_once()

    def test_failed_upload_stays_draft_and_retry_only_uploads_missing_assets(self):
        self.upload_failure = "install.sh"
        with self.assertRaises(subprocess.CalledProcessError):
            release.publish_bundle(self.directory)
        self.assertTrue(self.draft)
        self.assertNotIn("edit", self.operations)
        self.upload_failure = None
        self.operations.clear()
        release.publish_bundle(self.directory)
        self.assertEqual(self.operations, ["view", "upload", "upload", "view", "download", "edit"])
        self.assertFalse(self.draft)

    def test_retry_replaces_only_a_confirmed_empty_starter_on_a_draft(self):
        self.upload_failure = "install.sh"
        self.leave_placeholder = True
        with self.assertRaises(subprocess.CalledProcessError):
            release.publish_bundle(self.directory)
        self.assertEqual(self.starters, {"install.sh"})
        self.upload_failure = None
        self.operations.clear()
        release.publish_bundle(self.directory)
        self.assertEqual(self.operations, ["view", "view", "delete-starter", "upload", "upload", "view", "download", "edit"])
        self.assertFalse(self.draft)

    def test_public_release_never_deletes_a_starter(self):
        self.exists = True
        self.assets = {name: (self.directory / name).read_bytes() for name in release.BUNDLE_ASSETS}
        self.assets["install.sh"] = b""
        self.starters = {"install.sh"}
        with self.assertRaisesRegex(ValueError, "unexpected asset state"):
            release.publish_bundle(self.directory)
        self.assertEqual(self.operations, ["view"])

    def test_wrong_download_never_publishes(self):
        self.bad_download = True
        with self.assertRaisesRegex(ValueError, "downloaded GitHub release assets do not match"):
            release.publish_bundle(self.directory)
        self.assertTrue(self.draft)
        self.assertNotIn("edit", self.operations)

    def test_existing_public_release_cannot_acquire_missing_assets(self):
        self.exists = True
        with self.assertRaisesRegex(ValueError, "unexpected asset set"):
            release.publish_bundle(self.directory)
        self.assertEqual(self.operations, ["view"])

    def test_existing_public_release_is_read_only_even_on_retry(self):
        self.exists = True
        self.assets = {name: (self.directory / name).read_bytes() for name in release.BUNDLE_ASSETS}
        release.publish_bundle(self.directory)
        self.assertEqual(self.operations, ["view", "view", "download"])

    def prepare_repair_bundle_mode(self):
        self.enterContext(patch.dict(release.os.environ, {
            "GITHUB_EVENT_NAME": "workflow_dispatch",
            "GITHUB_REPOSITORY": release.CANONICAL_REPO,
            "GITHUB_REF": "refs/heads/main",
            "REPAIR_RELEASE": "true",
            "REPAIR_CONFIRMATION": "REPLACE v2.0.4",
            "CANDIDATE_VERSION": "2.0.4",
        }))


class ComposeTest(unittest.TestCase):
    def test_final_migration_chain_reads_java_and_sql_in_numeric_order(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(compose, "ROOT", Path(temp)):
            java, sql = (Path(temp) / directory for directory in compose.MIGRATIONS)
            java.mkdir(parents=True)
            sql.mkdir(parents=True)
            (java / "V1_2_9__first.java").touch()
            (java / "V1_2_91__second.java").touch()
            (sql / "V1_3_0__latest.sql").touch()
            (sql / "R__views.sql").touch()
            self.assertEqual(compose.migration_versions(), ["1.2.9", "1.2.91", "1.3.0"])
            (sql / "V1_2_91__duplicate.sql").touch()
            with self.assertRaisesRegex(ValueError, "unique versions"):
                compose.migration_versions()

    def test_upgrade_requires_exact_new_migrations_and_unchanged_history(self):
        baseline = ["1\t1.2.56\t123\t1"]
        extra = ["2\t1.2.57\t456\t1", "3\t1.2.67\t123\t1", "4\t1.2.68\t789\t1", "5\t1.2.69\t111\t1"]
        versions = ["1.2.56", "1.2.57", "1.2.67", "1.2.68", "1.2.69"]
        compose.check_upgrade_history(baseline, baseline + extra, versions)
        compose.check_upgrade_history(baseline + extra[:-1], baseline + extra, versions)
        compose.check_upgrade_history(baseline, baseline, versions[:1])
        for suffix in (extra[1:], [extra[1], extra[0], *extra[2:]], [extra[0], "3\t1.2.64\t321\t1", *extra[2:]]):
            with self.subTest(suffix=suffix), self.assertRaisesRegex(ValueError, "unexpected Flyway upgrade migrations"):
                compose.check_upgrade_history(baseline, baseline + suffix, versions)
        with self.assertRaisesRegex(ValueError, "released Flyway history changed"):
            compose.check_upgrade_history(baseline, ["1\t1.2.56\t789\t1"] + extra, versions)

    def test_fresh_install_requires_complete_migration_history(self):
        versions = ["1.1.2", "1.2.0", "1.2.69"]
        rows = ["1\t1.1.2\t123\t1", "2\t1.2.0\tNULL\t1", "3\t1.2.69\t456\t1"]
        compose.check_fresh_history(rows, versions)
        with self.assertRaisesRegex(ValueError, "unexpected Flyway fresh migrations"):
            compose.check_fresh_history([rows[0], rows[-1]], versions)

    def test_fresh_and_upgraded_databases_must_bind_their_own_clocks(self):
        self.assertEqual(set(compose.UPGRADE_STORAGE_OFFSETS), set(compose.UPGRADE_BASES))
        with patch.object(compose, "sql") as query:
            for version in (None, *compose.UPGRADE_BASES):
                with self.subTest(version=version):
                    query.return_value = "+00:00" if version is None else "+08:00"
                    compose.check_storage_clock(None, version)
                    query.return_value = "+08:00" if version is None else "+00:00"
                    with self.assertRaisesRegex(ValueError, "unexpected storage clock"):
                        compose.check_storage_clock(None, version)

    def test_205_upgrade_baseline_matches_verified_release_pins(self):
        schema, commit, pinned = compose.UPGRADE_BASES["2.0.5"]
        self.assertEqual(schema, "1.2.56")
        self.assertEqual(commit, "b9aad500c0978d71c3d958fcc7441ab2e033ad5d")
        self.assertEqual(pinned, {
            "server": "docker.io/laolupaojiao/easyshell-server:2.0.5@sha256:4140f326d9306cf2c3660a57523b09abf2808f0a21b7f9770145924a4ae6ff60",
            "web": "docker.io/laolupaojiao/easyshell-web:2.0.5@sha256:30b95a8a1a031491bc385ace316fff70c98a116348213ec4ff77ea7f4580faf8",
            "code-sandbox": "docker.io/laolupaojiao/easyshell-code-sandbox:2.0.5@sha256:15636e5ecc8d58e90937e0601379e0b47591ae514db892c690a2f9d882f6d4be",
        })

    def test_official_stack_is_isolated_and_images_cannot_be_substituted(self):
        project = "es-release-test"
        directory = Path("/tmp/es-release-test")
        candidate = {component: f"127.0.0.1:5000/{component}@sha256:" + "a" * 64 for component in release.COMPONENTS}
        services = {}
        for name, component in compose.SERVICES.items():
            services[name] = {"image": candidate.get(component, f"{component}:8@sha256:" + "b" * 64),
                              "container_name": name, "ports": ["18080:18080"], "environment": {}}
        config = {"name": project, "services": services,
                  "volumes": {"data": {"name": project + "_data"}},
                  "networks": {"data_internal": {"name": project + "_data_internal", "internal": True, "ipam": {}}}}
        for arch in ("amd64", "arm64"):
            with self.subTest(arch=arch):
                isolated = compose.isolated(copy.deepcopy(config), directory, project, candidate, arch=arch)
                for name, service in isolated["services"].items():
                    self.assertNotIn("ports", service)
                    self.assertNotIn("container_name", service)
                    expected_arch = "amd64" if name == "easyshell-code-sandbox" else arch
                    self.assertEqual(service["platform"], f"linux/{expected_arch}")
                sandbox_env = isolated["services"]["easyshell-code-sandbox"]["environment"]
                self.assertEqual(sandbox_env.get("EASHELL_SANDBOX_DEEP_CHECKS"), "1" if arch == "amd64" else None)
        config["services"]["easyshell-server"]["platform"] = "linux/amd64"
        with self.assertRaisesRegex(ValueError, "unexpected Compose platform"):
            compose.isolated(copy.deepcopy(config), directory, project, candidate, arch="arm64")
        config["services"]["easyshell-server"]["image"] = "easyshell-server:latest"
        with self.assertRaisesRegex(ValueError, "unverified image"):
            compose.isolated(config, directory, project, candidate, arch="amd64")

    def test_compose_requires_a_matching_native_github_hosted_runner(self):
        with patch.dict(compose.os.environ, {"GITHUB_ACTIONS": "true", "RUNNER_ENVIRONMENT": "github-hosted",
                                            "RUNNER_ARCH": "ARM64"}, clear=True):
            compose.require_native_runner("arm64")
            with self.assertRaisesRegex(ValueError, "native amd64"):
                compose.require_native_runner("amd64")
            with patch.dict(compose.os.environ, {"RUNNER_ARCH": "X64"}):
                compose.require_native_runner("amd64")
            with patch.dict(compose.os.environ, {"RUNNER_ENVIRONMENT": "self-hosted"}), \
                    self.assertRaisesRegex(ValueError, "GitHub-hosted native arm64"):
                compose.require_native_runner("arm64")


if __name__ == "__main__":
    unittest.main(verbosity=2)
