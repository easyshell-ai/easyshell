#!/usr/bin/env python3
"""Generate and verify digest-bound SBOM/scan evidence for release images.

Trivy receives an extracted view with only the exact manifest for its target
platform. The original OCI archive is hashed and retained for publication.

Only the Python standard library is required.  SBOM generation uses the
Trivy binary that the release workflow already pins for image scanning.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

SCHEMA = "easyshell.image-security-evidence/v1"
DIGEST_RE = re.compile(r"^sha256:[0-9a-f]{64}$")
PLATFORM_RE = re.compile(r"^[a-z0-9][a-z0-9._-]*/[a-z0-9][a-z0-9._-]*(?:/[a-z0-9][a-z0-9._-]*)?$")
INDEX_MEDIA_TYPES = {
    "application/vnd.oci.image.index.v1+json",
    "application/vnd.docker.distribution.manifest.list.v2+json",
}
IMAGE_MEDIA_TYPES = {
    "application/vnd.oci.image.manifest.v1+json",
    "application/vnd.docker.distribution.manifest.v2+json",
}


class EvidenceError(RuntimeError):
    pass


def utc_now() -> str:
    return datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def sha256_bytes(data: bytes) -> str:
    return "sha256:" + hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return "sha256:" + digest.hexdigest()


def write_json(path: Path, payload: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_name(path.name + ".tmp")
    temp.write_text(json.dumps(payload, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    os.replace(temp, path)


class OciArchive:
    """Read entries from an OCI layout directory or OCI archive tarball."""

    def __init__(self, path: Path):
        self.path = path
        self._tar: tarfile.TarFile | None = None
        if path.is_dir():
            if not (path / "index.json").is_file():
                raise EvidenceError(f"{path} is not an OCI layout: index.json is missing")
        elif path.is_file():
            self._tar = tarfile.open(path, "r:*")
        else:
            raise EvidenceError(f"OCI archive not found: {path}")

    @contextmanager
    def open(self, name: str):
        if self._tar is None:
            target = self.path / name
            if not target.is_file():
                raise EvidenceError(f"OCI archive entry not found: {name}")
            with target.open("rb") as handle:
                yield handle
        else:
            try:
                member = self._tar.getmember(name)
            except KeyError as exc:
                raise EvidenceError(f"OCI archive entry not found: {name}") from exc
            if not member.isfile():
                raise EvidenceError(f"OCI archive entry is not a regular file: {name}")
            with self._tar.extractfile(member) as handle:
                yield handle

    def read(self, name: str) -> bytes:
        with self.open(name) as handle:
            return handle.read()

    def close(self) -> None:
        if self._tar is not None:
            self._tar.close()


def parse_platform(value: str) -> tuple[str, str, str]:
    if not PLATFORM_RE.match(value):
        raise EvidenceError(f"invalid platform: {value!r} (expected os/arch[/variant])")
    parts = value.split("/")
    return parts[0], parts[1], parts[2] if len(parts) == 3 else ""


def platform_slug(value: str) -> str:
    return value.replace("/", "-")


def parse_tags(value: str) -> list[str]:
    return [line.strip() for line in value.splitlines() if line.strip()]


def blob_name(descriptor: dict[str, Any]) -> str:
    digest, size = descriptor.get("digest"), descriptor.get("size")
    if not isinstance(digest, str) or not DIGEST_RE.fullmatch(digest) or type(size) is not int or size < 0:
        raise EvidenceError(f"invalid OCI blob descriptor: {descriptor}")
    return "blobs/sha256/" + digest.split(":", 1)[1]


def read_manifest_document(archive: OciArchive, manifest: dict[str, Any]) -> dict[str, Any]:
    data = archive.read(blob_name(manifest))
    if len(data) != manifest["size"] or sha256_bytes(data) != manifest["digest"]:
        raise EvidenceError(f"blob {manifest['digest']} size or content hash mismatch")
    try:
        document = json.loads(data)
    except json.JSONDecodeError as exc:
        raise EvidenceError(f"manifest {manifest['digest']} is not valid JSON") from exc
    if not isinstance(document, dict):
        raise EvidenceError(f"manifest {manifest['digest']} is not a JSON object")
    return document


def dedupe_manifests(manifests: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Drop duplicate tag entries that point at the same manifest digest."""
    seen: set[str] = set()
    unique: list[dict[str, Any]] = []
    for manifest in manifests:
        digest = manifest.get("digest")
        if isinstance(digest, str):
            if digest in seen:
                continue
            seen.add(digest)
        unique.append(manifest)
    return unique


def image_descriptors(index: dict[str, Any]) -> list[dict[str, Any]]:
    return dedupe_manifests([
        manifest
        for manifest in index.get("manifests") or []
        if isinstance(manifest, dict)
        and (manifest.get("annotations") or {}).get("vnd.docker.reference.type")
        != "attestation-manifest"
        and (manifest.get("platform") or {}).get("os") != "unknown"
        and (manifest.get("platform") or {}).get("architecture") != "unknown"
    ])


def image_manifests(archive, descriptors):
    for descriptor in descriptors:
        document = read_manifest_document(archive, descriptor)
        if descriptor.get("mediaType") in INDEX_MEDIA_TYPES:
            yield from image_manifests(archive, image_descriptors(document))
        elif descriptor.get("mediaType") in IMAGE_MEDIA_TYPES:
            config = read_manifest_document(archive, document["config"])
            declared = descriptor.get("platform") or {}
            if any(key in declared and declared[key] != config.get(key) for key in ("os", "architecture")):
                raise EvidenceError(f"OCI manifest {descriptor['digest']} platform differs from its config")
            yield descriptor, document, config
        else:
            raise EvidenceError(f"unsupported OCI media type: {descriptor.get('mediaType')}")


def select_platform(manifests, platform):
    operating_system, architecture, variant = parse_platform(platform)
    matches = {descriptor["digest"]: (descriptor, document)
               for descriptor, document, config in manifests
               if config.get("os") == operating_system and config.get("architecture") == architecture
               and (not variant or config.get("variant", (descriptor.get("platform") or {}).get("variant")) == variant)}
    if len(matches) != 1:
        raise EvidenceError(f"OCI index has {'multiple manifests' if matches else 'no manifest'} for {platform}")
    return next(iter(matches.values()))


def write_platform_view(archive, path, descriptor, document):
    """Expose one exact manifest and its verified blobs as an OCI layout directory."""
    (path / "blobs/sha256").mkdir(parents=True)
    for blob in dedupe_manifests([descriptor, document["config"], *document["layers"]]):
        name = blob_name(blob)
        digest = hashlib.sha256()
        size = 0
        with archive.open(name) as source, (path / name).open("wb") as target:
            for chunk in iter(lambda: source.read(1024 * 1024), b""):
                target.write(chunk)
                digest.update(chunk)
                size += len(chunk)
        if size != blob["size"] or "sha256:" + digest.hexdigest() != blob["digest"]:
            raise EvidenceError(f"blob {blob['digest']} size or content hash mismatch")
    write_json(path / "oci-layout", {"imageLayoutVersion": "1.0.0"})
    write_json(path / "index.json", {
        "schemaVersion": 2,
        "mediaType": "application/vnd.oci.image.index.v1+json",
        "manifests": [descriptor],
    })


def trivy_version(trivy: str) -> str:
    try:
        result = subprocess.run(
            [trivy, "--version"], capture_output=True, text=True, check=False, timeout=60
        )
    except OSError:
        return "unknown"
    match = re.search(r"Version:\s*v?([0-9][^\s]*)", result.stdout + "\n" + result.stderr)
    return match.group(1) if match else "unknown"


def generate_sbom(trivy: str, archive: Path, platform: str, output: Path) -> dict[str, Any]:
    command = [
        trivy,
        "image",
        "--input",
        str(archive),
        "--platform",
        platform,
        "--format",
        "cyclonedx",
        "--output",
        str(output),
    ]
    try:
        result = subprocess.run(command, capture_output=True, text=True, check=False)
    except OSError as exc:
        raise EvidenceError(f"failed to run {trivy}: {exc}") from exc
    if result.returncode != 0:
        detail = (result.stderr or result.stdout or "").strip()
        raise EvidenceError(f"trivy SBOM failed for {platform} (exit {result.returncode}): {detail}")
    if not output.is_file() or output.stat().st_size == 0:
        raise EvidenceError(f"trivy did not write an SBOM for {platform}: {output}")
    try:
        document = json.loads(output.read_text(encoding="utf-8"))
    except json.JSONDecodeError as exc:
        raise EvidenceError(f"SBOM is not valid JSON: {output}") from exc
    if document.get("bomFormat") != "CycloneDX":
        raise EvidenceError(f"SBOM is not CycloneDX: {output}")
    components = document.get("components")
    return {
        "format": "CycloneDX",
        "specVersion": document.get("specVersion", "unknown"),
        "componentCount": len(components) if isinstance(components, list) else 0,
    }


def scan_image(args, layout, output):
    scan = subprocess.run([
        args.trivy, "image", "--input", str(layout), "--platform", args.scan_platform,
        "--scanners", "vuln", "--severity", "CRITICAL,HIGH", "--ignore-unfixed",
        "--exit-code", "1", "--ignorefile", args.ignorefile,
        "--format", "json", "--output", str(output),
    ], check=False)
    if scan.returncode and not output.is_file():
        scan.check_returncode()
    try:
        document = json.loads(output.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise EvidenceError("Trivy did not write a valid JSON scan report") from exc
    if not isinstance(document, dict):
        raise EvidenceError("scan report is not a JSON object")
    if scan.returncode:
        # Failed jobs do not upload the OCI archive. Retain only package diagnostics in CI.
        for result in document.get("Results") or []:
            for finding in result.get("Vulnerabilities") or []:
                fields = {key: finding.get(key) for key in (
                    "VulnerabilityID", "Severity", "PkgName", "InstalledVersion", "FixedVersion")}
                print("Trivy finding: " + json.dumps(fields, ensure_ascii=True), file=sys.stderr)
        scan.check_returncode()
    return document


def scan_summary(report: dict[str, Any]) -> dict[str, int]:
    counts = {"CRITICAL": 0, "HIGH": 0, "MEDIUM": 0, "LOW": 0, "UNKNOWN": 0}
    results = report.get("Results")
    if results is None:
        results = []
    if not isinstance(results, list):
        raise EvidenceError("Trivy scan report has a non-list Results field")
    for result in results:
        vulnerabilities = result.get("Vulnerabilities") or []
        if not isinstance(vulnerabilities, list):
            raise EvidenceError("Trivy scan report has a non-list Vulnerabilities field")
        for vulnerability in vulnerabilities:
            severity = str(vulnerability.get("Severity", "UNKNOWN")).upper()
            if severity not in counts:
                severity = "UNKNOWN"
            counts[severity] += 1
    counts["total"] = sum(counts.values())
    return {
        "critical": counts["CRITICAL"],
        "high": counts["HIGH"],
        "medium": counts["MEDIUM"],
        "low": counts["LOW"],
        "unknown": counts["UNKNOWN"],
        "total": counts["total"],
    }


def file_record(path: Path, base: Path) -> dict[str, Any]:
    return {
        "file": str(path.relative_to(base)),
        "sha256": sha256_file(path),
        "size": path.stat().st_size,
    }


def generate(args: argparse.Namespace) -> int:
    archive_path = Path(args.archive)
    output_root = Path(args.output_dir)
    tags = parse_tags(args.image_tags)
    platforms = [item.strip() for item in args.platforms.split(",") if item.strip()]
    if not platforms or len(set(platforms)) != len(platforms) or args.scan_platform not in platforms:
        raise EvidenceError("unique --platforms entries must include --scan-platform")

    archive = OciArchive(archive_path)
    try:
        index_bytes = archive.read("index.json")
        try:
            index = json.loads(index_bytes)
        except json.JSONDecodeError as exc:
            raise EvidenceError("OCI index.json is not valid JSON") from exc
        index_digest = sha256_bytes(index_bytes)
        descriptors = image_descriptors(index)
        roots = {item["digest"]: [item] for item in descriptors}
        roots[index_digest] = descriptors
        image_digest = args.image_digest or (descriptors[0]["digest"] if len(descriptors) == 1 else index_digest)
        if image_digest not in roots:
            raise EvidenceError(f"--image-digest {image_digest} is not present as an OCI archive root")
        manifests = list(image_manifests(archive, roots[image_digest]))
        selected = {platform: select_platform(manifests, platform) for platform in platforms}
        if {item[0]["digest"] for item in selected.values()} != {item[0]["digest"] for item in manifests}:
            raise EvidenceError("OCI image has additional platforms outside --platforms")

        run_dir = output_root / f"{re.sub(r'[^A-Za-z0-9_.-]+', '-', args.component)}-{image_digest.split(':', 1)[1]}"
        if run_dir.exists():
            shutil.rmtree(run_dir)
        run_dir.mkdir(parents=True)

        scanner = {"name": "trivy", "version": trivy_version(args.trivy)}
        platform_records: dict[str, Any] = {}
        scan_path = run_dir / f"scan-{platform_slug(args.scan_platform)}.json"
        for platform, (manifest, document) in selected.items():
            slug = platform_slug(platform)
            sbom_path = run_dir / f"sbom-{slug}.cdx.json"
            # Trivy's OCI directory transport uses the first descriptor, regardless of
            # --platform. Both reports therefore consume the identical single-manifest view.
            with tempfile.TemporaryDirectory(prefix="trivy-oci-", dir=output_root) as tmp:
                layout = Path(tmp) / "layout"
                write_platform_view(archive, layout, manifest, document)
                if platform == args.scan_platform:
                    scan_document = scan_image(args, layout, scan_path)
                sbom_info = generate_sbom(args.trivy, layout, platform, sbom_path)
            sbom_info.update(file_record(sbom_path, run_dir))
            platform_records[platform] = {
                "manifestDigest": manifest["digest"],
                "manifestSize": manifest["size"],
                "sbom": sbom_info,
            }

        scan_info = {
            "platform": args.scan_platform,
            "manifestDigest": selected[args.scan_platform][0]["digest"],
            "scanner": scanner,
            "summary": scan_summary(scan_document),
        }
        scan_info.update(file_record(scan_path, run_dir))

        evidence = {
            "schema": SCHEMA,
            "generatedAt": utc_now(),
            "component": args.component,
            "imageTags": tags,
            "archive": {
                "file": archive_path.name,
                "sha256": sha256_file(archive_path) if archive_path.is_file() else "unknown",
            },
            "imageDigest": image_digest,
            "indexDigest": index_digest,
            "platforms": platform_records,
            "scan": scan_info,
            "scanner": scanner,
            "source": {
                "gitCommit": os.environ.get("GITHUB_SHA", ""),
                "gitRef": os.environ.get("GITHUB_REF", ""),
                "workflowRunId": os.environ.get("GITHUB_RUN_ID", ""),
            },
            "digestVerified": False,
        }
        write_json(run_dir / "evidence.json", evidence)
    finally:
        archive.close()

    print(f"image evidence: {run_dir / 'evidence.json'}")
    print(f"image digest:   {image_digest}")
    for platform in platforms:
        print(f"{platform}: {platform_records[platform]['manifestDigest']}")
    return 0


def parse_tag_digests(values: list[str]) -> dict[str, str]:
    if not values:
        raise EvidenceError("at least one --tag-digest TAG=sha256:... is required")
    result: dict[str, str] = {}
    for value in values:
        tag, separator, digest = value.partition("=")
        if not separator or not tag or not DIGEST_RE.match(digest):
            raise EvidenceError(f"invalid --tag-digest value: {value!r}")
        result[tag] = digest
    return result


def check_record(base: Path, record: dict[str, Any], label: str) -> None:
    name = record.get("file")
    expected = record.get("sha256")
    if not isinstance(name, str) or not isinstance(expected, str):
        raise EvidenceError(f"{label} record is incomplete")
    target = base / name
    if not target.is_file():
        raise EvidenceError(f"{label} file is missing: {target}")
    actual = sha256_file(target)
    if actual != expected:
        raise EvidenceError(f"{label} hash mismatch: {target} is {actual}, expected {expected}")


def read_evidence(evidence_path: Path) -> dict[str, Any]:
    try:
        evidence = json.loads(evidence_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise EvidenceError(f"cannot read evidence {evidence_path}: {exc}") from exc
    if evidence.get("schema") != SCHEMA:
        raise EvidenceError(f"unexpected evidence schema: {evidence.get('schema')!r}")
    image_digest = evidence.get("imageDigest")
    if not isinstance(image_digest, str) or not DIGEST_RE.match(image_digest):
        raise EvidenceError("evidence has no valid imageDigest")

    base = evidence_path.parent
    platforms = evidence.get("platforms")
    if not isinstance(platforms, dict) or not platforms:
        raise EvidenceError("evidence has no platform records")
    for platform, record in platforms.items():
        if not isinstance(record, dict):
            raise EvidenceError(f"invalid platform record for {platform}")
        manifest_digest = record.get("manifestDigest")
        if not isinstance(manifest_digest, str) or not DIGEST_RE.match(manifest_digest):
            raise EvidenceError(f"invalid manifest digest for {platform}")
        sbom = record.get("sbom")
        if not isinstance(sbom, dict):
            raise EvidenceError(f"missing SBOM record for {platform}")
        check_record(base, sbom, f"SBOM {platform}")
    scan = evidence.get("scan")
    if not isinstance(scan, dict):
        raise EvidenceError("evidence has no scan record")
    if scan.get("platform") not in platforms or scan.get("manifestDigest") != platforms[scan["platform"]]["manifestDigest"]:
        raise EvidenceError("scan and SBOM manifest digests do not match")
    check_record(base, scan, "scan report")
    return evidence


def verify(args: argparse.Namespace) -> int:
    evidence_path = Path(args.evidence)
    evidence = read_evidence(evidence_path)
    image_digest = evidence["imageDigest"]
    tag_digests = parse_tag_digests(args.tag_digest)
    mismatches = {
        tag: digest for tag, digest in tag_digests.items() if digest != image_digest
    }
    if mismatches:
        details = ", ".join(f"{tag}={digest}" for tag, digest in mismatches.items())
        raise EvidenceError(
            "published digest does not match the scanned archive digest "
            f"{image_digest}: {details}"
        )

    evidence["digestVerified"] = True
    evidence["publication"] = {
        "verifiedAt": utc_now(),
        "tags": tag_digests,
    }
    write_json(evidence_path, evidence)
    print(f"verified {image_digest} on {len(tag_digests)} tag(s)")
    for tag, digest in tag_digests.items():
        print(f"{tag}: {digest}")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="command", required=True)

    generator = subparsers.add_parser("generate", help="create SBOM + evidence for an OCI archive")
    generator.add_argument("--archive", required=True, help="OCI archive tarball or layout directory")
    generator.add_argument("--component", required=True)
    generator.add_argument("--platforms", required=True, help="comma-separated os/arch[/variant] list")
    generator.add_argument("--image-digest", default="", help="image/index digest reported by the builder")
    generator.add_argument("--image-tags", default="", help="newline-separated published image tags")
    generator.add_argument("--ignorefile", default=".trivyignore")
    generator.add_argument("--scan-platform", default="linux/amd64")
    generator.add_argument("--output-dir", required=True)
    generator.add_argument("--trivy", default=os.environ.get("TRIVY", "trivy"))
    generator.set_defaults(handler=generate)

    verifier = subparsers.add_parser("verify", help="bind evidence to the published registry digest")
    verifier.add_argument("--evidence", required=True)
    verifier.add_argument("--tag-digest", action="append", default=[], metavar="TAG=sha256:...")
    verifier.set_defaults(handler=verify)
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        return args.handler(args)
    except (EvidenceError, OSError, subprocess.CalledProcessError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
