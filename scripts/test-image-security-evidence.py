#!/usr/bin/env python3
"""OCI evidence tests; set TEST_REAL_TRIVY to a Trivy binary for the native check."""
from __future__ import annotations

import hashlib
import gzip
import io
import json
import os
import subprocess
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parent.parent
SCRIPT = ROOT / "scripts" / "image-security-evidence.py"


def sha256(data: bytes) -> str:
    return "sha256:" + hashlib.sha256(data).hexdigest()


class ImageEvidenceTests(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.layout = self.root / "layout"
        self.archive = self.root / "image.tar"
        self.output = self.root / "evidence"
        self.trivy = self.root / "trivy"
        self.trivy.write_text(
            "#!/usr/bin/env python3\n"
            "import json, os, sys\n"
            "from pathlib import Path\n"
            "args = sys.argv[1:]\n"
            "if args and args[0] == '--version':\n"
            "    print('Version: 0.76.2')\n"
            "    sys.exit(0)\n"
            "platform = args[args.index('--platform') + 1]\n"
            "out = Path(args[args.index('--output') + 1])\n"
            "layout = Path(args[args.index('--input') + 1])\n"
            "desc, = json.loads((layout / 'index.json').read_text())['manifests']\n"
            "def blob(digest): return json.loads((layout / 'blobs/sha256' / digest.split(':')[1]).read_text())\n"
            "manifest = blob(desc['digest'])\n"
            "config = blob(manifest['config']['digest'])\n"
            "assert platform == config['os'] + '/' + config['architecture']\n"
            "if args[args.index('--format') + 1] == 'json':\n"
            "    assert '--exit-code' in args and '--ignore-unfixed' in args\n"
            "    out.write_text(json.dumps({'Results': [{'Vulnerabilities': [{'Severity':'CRITICAL', "
            "'PkgName':'fixture-pkg', 'FixedVersion':'1.2.3', 'Description':'not-for-log'}, "
            "{'Severity':'HIGH'}]}], 'manifest': desc['digest']}))\n"
            "    sys.exit(int(os.environ.get('MOCK_SCAN_EXIT', '0')))\n"
            "else:\n"
            "    out.write_text(json.dumps({'bomFormat': 'CycloneDX', 'specVersion': '1.6', "
            "'components': [{'name': 'pkg-' + platform}], 'manifest': desc['digest']}))\n",
            encoding="utf-8",
        )
        self.trivy.chmod(0o755)
        self.image_digest = self.make_layout()

    def make_layout(self, corrupt_manifest: bool = False, nested: bool = False) -> str:
        blobs = self.layout / "blobs" / "sha256"
        blobs.mkdir(parents=True, exist_ok=True)
        manifests = []
        # arm64 first: using Trivy's first-manifest selection for amd64 would be wrong.
        for name in ("arm64", "amd64"):
            def put(content, media_type):
                digest = sha256(content)
                (blobs / digest.split(":", 1)[1]).write_bytes(content)
                return {"mediaType": media_type, "digest": digest, "size": len(content)}

            layer = io.BytesIO()
            with tarfile.open(fileobj=layer, mode="w") as archive:
                for path, data in {
                    "etc/os-release": b'ID=alpine\nVERSION_ID=3.22.0\n',
                    "lib/apk/db/installed": (
                        f"P:easyshell-fixture-{name}\nV:1.0-r0\nA:{name}\nS:10\nI:10\n"
                        "T:release test fixture\nU:https://example.invalid\nL:MIT\n\n"
                    ).encode(),
                }.items():
                    entry = tarfile.TarInfo(path)
                    entry.size = len(data)
                    archive.addfile(entry, io.BytesIO(data))
            uncompressed = layer.getvalue()
            config = put(json.dumps({
                "os": "linux", "architecture": name,
                "rootfs": {"type": "layers", "diff_ids": [sha256(uncompressed)]},
            }).encode(), "application/vnd.oci.image.config.v1+json")
            layer_blob = put(gzip.compress(uncompressed), "application/vnd.oci.image.layer.v1.tar+gzip")
            content = json.dumps(
                {
                    "schemaVersion": 2,
                    "mediaType": "application/vnd.oci.image.manifest.v1+json",
                    "config": config,
                    "layers": [layer_blob],
                },
                sort_keys=True,
            ).encode()
            digest = sha256(content)
            tampered = corrupt_manifest and name == "amd64"
            blob = content + (b"tampered" if tampered else b"")
            (blobs / digest.split(":", 1)[1]).write_bytes(blob)
            manifests.append(
                {
                    "mediaType": "application/vnd.oci.image.manifest.v1+json",
                    "digest": digest,
                    "size": len(blob),
                    "platform": {"os": "linux", "architecture": name},
                }
            )
        # buildx adds attestation manifests even when provenance/SBOM are
        # disabled for the image build. They must never be selected as an image.
        attestation = {
            "mediaType": "application/vnd.oci.image.manifest.v1+json",
            "digest": "sha256:" + "0" * 64,
            "size": 0,
            "platform": {"os": "unknown", "architecture": "unknown"},
            "annotations": {"vnd.docker.reference.type": "attestation-manifest"},
        }
        if nested:
            nested_document = {
                "schemaVersion": 2,
                "mediaType": "application/vnd.oci.image.index.v1+json",
                "manifests": manifests + [attestation],
            }
            nested_bytes = json.dumps(nested_document, sort_keys=True).encode()
            nested_digest = sha256(nested_bytes)
            (blobs / nested_digest.split(":", 1)[1]).write_bytes(nested_bytes)
            index = {
                "schemaVersion": 2,
                "manifests": [
                    {
                        "mediaType": "application/vnd.oci.image.index.v1+json",
                        "digest": nested_digest,
                        "size": len(nested_bytes),
                        "annotations": {"org.opencontainers.image.created": "2026-11-20T00:00:00Z"},
                    }
                ],
            }
            expected_digest = nested_digest
        else:
            index = {"schemaVersion": 2, "manifests": manifests}
            expected_digest = sha256(json.dumps(index, sort_keys=True).encode())
        # buildx writes one index entry per published tag, even when both
        # point at the same manifest digest. Reproduce that duplicate.
        index["manifests"] = index["manifests"] + [
            dict(index["manifests"][0], annotations={
                "org.opencontainers.image.ref.name": "duplicate-tag",
                "vnd.docker.reference.type": "image-manifest",
            })
        ]
        index_bytes = json.dumps(index, sort_keys=True).encode()
        if not nested:
            expected_digest = sha256(index_bytes)
        (self.layout / "index.json").write_bytes(index_bytes)
        (self.layout / "oci-layout").write_text('{"imageLayoutVersion":"1.0.0"}', encoding="utf-8")
        with tarfile.open(self.archive, "w") as archive:
            for path in sorted(self.layout.rglob("*")):
                if path.is_dir():
                    continue
                archive.add(path, arcname=str(path.relative_to(self.layout)))
        return expected_digest

    def run_script(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [sys.executable, str(SCRIPT), *args],
            capture_output=True,
            text=True,
            check=False,
            env={**os.environ, "GITHUB_SHA": "a" * 40, "GITHUB_REF": "refs/tags/v1.2.3"},
        )

    def generate(self, *extra: str) -> subprocess.CompletedProcess[str]:
        return self.run_script(
            "generate",
            "--archive",
            str(self.archive),
            "--component",
            "server",
            "--platforms",
            "linux/amd64,linux/arm64",
            "--image-tags",
            "ghcr.io/example/easyshell-server:1.2.3\ndocker.io/example/easyshell-server:1.2.3",
            "--output-dir",
            str(self.output),
            "--trivy",
            str(self.trivy),
            *extra,
        )

    def evidence_path(self) -> Path:
        paths = list(self.output.glob("server-*/evidence.json"))
        self.assertEqual(len(paths), 1, paths)
        return paths[0]

    def test_generate_records_digest_bound_sbom_and_scan(self) -> None:
        archive_digest = sha256(self.archive.read_bytes())
        result = self.generate()
        self.assertEqual(result.returncode, 0, result.stderr)

        evidence = json.loads(self.evidence_path().read_text(encoding="utf-8"))
        self.assertEqual(evidence["schema"], "easyshell.image-security-evidence/v1")
        self.assertEqual(evidence["imageDigest"], self.image_digest)
        self.assertEqual(evidence["archive"]["sha256"], archive_digest)
        self.assertEqual(sha256(self.archive.read_bytes()), archive_digest)
        self.assertEqual(evidence["component"], "server")
        self.assertEqual(len(evidence["imageTags"]), 2)
        self.assertEqual(set(evidence["platforms"]), {"linux/amd64", "linux/arm64"})
        self.assertEqual(evidence["scan"]["summary"]["critical"], 1)
        self.assertEqual(evidence["scan"]["summary"]["high"], 1)
        self.assertEqual(evidence["scanner"], {"name": "trivy", "version": "0.76.2"})
        self.assertFalse(evidence["digestVerified"])

        for platform, record in evidence["platforms"].items():
            sbom = self.evidence_path().parent / record["sbom"]["file"]
            self.assertTrue(sbom.is_file(), platform)
            self.assertEqual(sha256(sbom.read_bytes()), record["sbom"]["sha256"])
            self.assertEqual(record["sbom"]["format"], "CycloneDX")
            self.assertEqual(json.loads(sbom.read_text())["manifest"], record["manifestDigest"])
        scan_file = self.evidence_path().parent / evidence["scan"]["file"]
        self.assertEqual(sha256(scan_file.read_bytes()), evidence["scan"]["sha256"])
        self.assertEqual(json.loads(scan_file.read_text())["manifest"], evidence["platforms"]["linux/amd64"]["manifestDigest"])
        self.assertEqual(evidence["scan"]["manifestDigest"], evidence["platforms"]["linux/amd64"]["manifestDigest"])

    def test_nested_buildx_index_binds_to_builder_digest(self) -> None:
        nested_digest = self.make_layout(nested=True)
        result = self.generate()
        self.assertEqual(result.returncode, 0, result.stderr)
        evidence = json.loads(self.evidence_path().read_text(encoding="utf-8"))
        self.assertEqual(evidence["imageDigest"], nested_digest)
        self.assertNotEqual(evidence["indexDigest"], nested_digest)
        digests = {
            record["manifestDigest"] for record in evidence["platforms"].values()
        }
        self.assertEqual(len(digests), 2)

        explicit = self.generate("--image-digest", nested_digest)
        self.assertEqual(explicit.returncode, 0, explicit.stderr)
        wrong = self.generate("--image-digest", "sha256:" + "0" * 64)
        self.assertEqual(wrong.returncode, 1)
        self.assertIn("not present", wrong.stderr)

    def test_verify_binds_registry_digest_to_published_tags(self) -> None:
        self.assertEqual(self.generate().returncode, 0)
        evidence_path = self.evidence_path()
        result = self.run_script(
            "verify",
            "--evidence",
            str(evidence_path),
            "--tag-digest",
            f"ghcr.io/example/easyshell-server:1.2.3={self.image_digest}",
            "--tag-digest",
            f"docker.io/example/easyshell-server:1.2.3={self.image_digest}",
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        evidence = json.loads(evidence_path.read_text(encoding="utf-8"))
        self.assertTrue(evidence["digestVerified"])
        self.assertEqual(
            evidence["publication"]["tags"],
            {
                "ghcr.io/example/easyshell-server:1.2.3": self.image_digest,
                "docker.io/example/easyshell-server:1.2.3": self.image_digest,
            },
        )

    def test_verify_rejects_a_different_published_digest(self) -> None:
        self.assertEqual(self.generate().returncode, 0)
        result = self.run_script(
            "verify",
            "--evidence",
            str(self.evidence_path()),
            "--tag-digest",
            "ghcr.io/example/easyshell-server:1.2.3=sha256:" + "0" * 64,
        )
        self.assertEqual(result.returncode, 1)
        self.assertIn("does not match", result.stderr)

    def test_verify_rejects_tampered_sbom(self) -> None:
        self.assertEqual(self.generate().returncode, 0)
        evidence = json.loads(self.evidence_path().read_text(encoding="utf-8"))
        sbom = self.evidence_path().parent / evidence["platforms"]["linux/amd64"]["sbom"]["file"]
        sbom.write_text("{}", encoding="utf-8")
        result = self.run_script(
            "verify",
            "--evidence",
            str(self.evidence_path()),
            "--tag-digest",
            f"ghcr.io/example/easyshell-server:1.2.3={self.image_digest}",
        )
        self.assertEqual(result.returncode, 1)
        self.assertIn("hash mismatch", result.stderr)

    def test_generate_rejects_missing_platform(self) -> None:
        result = self.run_script(
            "generate",
            "--archive",
            str(self.archive),
            "--component",
            "server",
            "--platforms",
            "windows/amd64",
            "--scan-platform",
            "windows/amd64",
            "--output-dir",
            str(self.output),
            "--trivy",
            str(self.trivy),
        )
        self.assertEqual(result.returncode, 1)
        self.assertIn("no manifest for windows/amd64", result.stderr)

    def test_generate_rejects_tampered_manifest_blob(self) -> None:
        self.make_layout(corrupt_manifest=True)
        result = self.generate()
        self.assertEqual(result.returncode, 1)
        self.assertIn("content hash mismatch", result.stderr)

    def test_failed_vulnerability_gate_creates_no_release_evidence(self) -> None:
        with patch.dict(os.environ, MOCK_SCAN_EXIT="1"):
            result = self.generate()
        self.assertEqual(result.returncode, 1)
        self.assertIn("fixture-pkg", result.stderr)
        self.assertIn("1.2.3", result.stderr)
        self.assertNotIn("not-for-log", result.stderr)
        self.assertFalse(list(self.output.rglob("evidence.json")))
        self.assertFalse(list(self.output.glob("trivy-oci-*")))

    @unittest.skipUnless(os.environ.get("TEST_REAL_TRIVY"), "TEST_REAL_TRIVY not set")
    def test_native_trivy_uses_the_exact_platform(self) -> None:
        digest = self.make_layout(nested=True)
        with patch.dict(os.environ, TRIVY_CACHE_DIR=str(self.root / "trivy-cache"),
                        TRIVY_SKIP_VERSION_CHECK="true", TRIVY_NO_PROGRESS="true"):
            result = self.generate("--image-digest", digest, "--trivy", os.environ["TEST_REAL_TRIVY"])
        self.assertEqual(result.returncode, 0, result.stderr)
        path = self.evidence_path()
        evidence = json.loads(path.read_text())
        for platform, row in evidence["platforms"].items():
            arch = platform.split("/")[1]
            sbom = json.loads((path.parent / row["sbom"]["file"]).read_text())
            package_names = {component["name"] for component in sbom["components"]}
            self.assertEqual({name for name in package_names if name.startswith("easyshell-fixture-")},
                             {f"easyshell-fixture-{arch}"})
        scan = json.loads((path.parent / evidence["scan"]["file"]).read_text())
        self.assertEqual(scan["Metadata"]["ImageConfig"]["architecture"], "amd64")

    def test_accepts_oci_layout_directory_and_validates_tag_digest_syntax(self) -> None:
        result = self.run_script(
            "generate",
            "--archive",
            str(self.layout),
            "--component",
            "server",
            "--platforms",
            "linux/amd64,linux/arm64",
            "--output-dir",
            str(self.output),
            "--trivy",
            str(self.trivy),
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        bad = self.run_script(
            "verify",
            "--evidence",
            str(self.evidence_path()),
            "--tag-digest",
            "not-a-digest",
        )
        self.assertEqual(bad.returncode, 1)
        self.assertIn("invalid --tag-digest", bad.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
