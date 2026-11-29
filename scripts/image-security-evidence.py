#!/usr/bin/env python3
"""Generate and verify digest-bound SBOM/scan evidence for release images.

The release workflow builds the image once into an OCI archive and scans that
archive.  It then rebuilds the same inputs for publishing and requires the
registry digest to equal the digest reported by the scanned build.  If the
digest differs, the release fails and the evidence is not uploaded.  SBOMs
and the scan report are stored next to the digest they describe, so the
published image and the security evidence cannot drift silently.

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

    def read(self, name: str) -> bytes:
        if self._tar is None:
            target = self.path / name
            if not target.is_file():
                raise EvidenceError(f"OCI archive entry not found: {name}")
            return target.read_bytes()
        try:
            member = self._tar.getmember(name)
        except KeyError as exc:
            raise EvidenceError(f"OCI archive entry not found: {name}") from exc
        handle = self._tar.extractfile(member)
        if handle is None:
            raise EvidenceError(f"OCI archive entry is not a file: {name}")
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


def select_manifest(index: dict[str, Any], platform: str) -> dict[str, Any]:
    os_name, architecture, variant = parse_platform(platform)
    manifests = index.get("manifests")
    if not isinstance(manifests, list) or not manifests:
        raise EvidenceError("OCI index has no manifests")

    matches: list[dict[str, Any]] = []
    for manifest in manifests:
        descriptor = manifest.get("platform") or {}
        if descriptor.get("os") != os_name or descriptor.get("architecture") != architecture:
            continue
        if variant and descriptor.get("variant", "") != variant:
            continue
        if (manifest.get("annotations") or {}).get("vnd.docker.reference.type") == "attestation-manifest":
            continue
        if descriptor.get("os") == "unknown" or descriptor.get("architecture") == "unknown":
            continue
        matches.append(manifest)

    if not matches and len(manifests) == 1 and not manifests[0].get("platform"):
        # Some single-platform exporters omit the platform object.
        matches = [manifests[0]]

    if not matches:
        raise EvidenceError(f"OCI index has no manifest for {platform}")
    if len(matches) > 1:
        raise EvidenceError(f"OCI index has multiple manifests for {platform}")
    return matches[0]


def verify_manifest_blob(archive: OciArchive, manifest: dict[str, Any]) -> None:
    digest = manifest.get("digest", "")
    if not DIGEST_RE.match(digest):
        raise EvidenceError(f"invalid manifest digest in OCI index: {digest!r}")
    expected_size = manifest.get("size")
    if not isinstance(expected_size, int) or expected_size < 0:
        raise EvidenceError("OCI index manifest is missing a valid size")
    data = archive.read("blobs/sha256/" + digest.split(":", 1)[1])
    if len(data) != expected_size:
        raise EvidenceError(f"manifest {digest} size mismatch: {len(data)} != {expected_size}")
    if sha256_bytes(data) != digest:
        raise EvidenceError(f"manifest {digest} content hash mismatch")


def read_manifest_document(archive: OciArchive, manifest: dict[str, Any]) -> dict[str, Any]:
    verify_manifest_blob(archive, manifest)
    data = archive.read("blobs/sha256/" + manifest["digest"].split(":", 1)[1])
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


def config_platform(archive: OciArchive, manifest: dict[str, Any]) -> str | None:
    """Read os/architecture from an image config when the index omits platform."""
    if manifest.get("mediaType") in INDEX_MEDIA_TYPES:
        return None
    try:
        document = read_manifest_document(archive, manifest)
        config = document.get("config") or {}
        digest = config.get("digest")
        if not isinstance(digest, str) or not DIGEST_RE.match(digest):
            return None
        data = archive.read("blobs/sha256/" + digest.split(":", 1)[1])
        parsed = json.loads(data)
        if not isinstance(parsed, dict):
            return None
        operating_system = parsed.get("os")
        architecture = parsed.get("architecture")
        if isinstance(operating_system, str) and isinstance(architecture, str):
            return f"{operating_system}/{architecture}"
    except (EvidenceError, json.JSONDecodeError, UnicodeDecodeError):
        return None
    return None


def select_platform_manifest(
    archive: OciArchive, index: dict[str, Any], platform: str
) -> dict[str, Any]:
    """Select by descriptor platform, preferring image manifests; then by config."""
    os_name, architecture, variant = parse_platform(platform)
    candidates = dedupe_manifests([
        manifest
        for manifest in index.get("manifests") or []
        if isinstance(manifest, dict)
        and (manifest.get("annotations") or {}).get("vnd.docker.reference.type")
        != "attestation-manifest"
        and (manifest.get("platform") or {}).get("os") != "unknown"
        and (manifest.get("platform") or {}).get("architecture") != "unknown"
    ])
    if not candidates:
        raise EvidenceError("OCI index has no image manifests")
    exact = []
    for manifest in candidates:
        descriptor = manifest.get("platform") or {}
        if descriptor.get("os") != os_name or descriptor.get("architecture") != architecture:
            continue
        if variant and descriptor.get("variant", "") != variant:
            continue
        exact.append(manifest)
    if len(exact) == 1:
        return exact[0]
    if len(exact) > 1:
        images = [m for m in exact if m.get("mediaType") not in INDEX_MEDIA_TYPES]
        if len(images) == 1:
            return images[0]
    by_config = [m for m in candidates if config_platform(archive, m) == platform]
    if len(by_config) == 1:
        return by_config[0]
    if len(candidates) == 1:
        return candidates[0]
    if exact:
        raise EvidenceError(f"OCI index has multiple manifests for {platform}")
    raise EvidenceError(f"OCI index has no manifest for {platform}")


def resolve_platform_manifest(
    archive: OciArchive, manifest: dict[str, Any], platform: str
) -> dict[str, Any]:
    """Follow a buildx-style nested index down to the platform manifest."""
    if manifest.get("mediaType") not in INDEX_MEDIA_TYPES:
        return manifest
    nested = read_manifest_document(archive, manifest)
    nested_manifest = select_platform_manifest(archive, nested, platform)
    verify_manifest_blob(archive, nested_manifest)
    return nested_manifest


def archive_digests(archive: OciArchive, index: dict[str, Any], index_bytes: bytes) -> set[str]:
    digests = {sha256_bytes(index_bytes)}
    manifests = index.get("manifests")
    if not isinstance(manifests, list):
        return digests
    for manifest in manifests:
        if not isinstance(manifest, dict) or not isinstance(manifest.get("digest"), str):
            continue
        if (manifest.get("annotations") or {}).get("vnd.docker.reference.type") == "attestation-manifest":
            continue
        digests.add(manifest["digest"])
        if manifest.get("mediaType") in INDEX_MEDIA_TYPES:
            try:
                nested = read_manifest_document(archive, manifest)
            except EvidenceError:
                continue
            for nested_manifest in nested.get("manifests") or []:
                if not isinstance(nested_manifest, dict):
                    continue
                if (nested_manifest.get("annotations") or {}).get(
                        "vnd.docker.reference.type") == "attestation-manifest":
                    continue
                if (nested_manifest.get("platform") or {}).get("os") == "unknown":
                    continue
                if (nested_manifest.get("platform") or {}).get("architecture") == "unknown":
                    continue
                if isinstance(nested_manifest.get("digest"), str):
                    digests.add(nested_manifest["digest"])
    return digests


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
        "--scanners",
        "vuln",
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
    if not platforms:
        raise EvidenceError("at least one --platforms entry is required")

    archive = OciArchive(archive_path)
    try:
        index_bytes = archive.read("index.json")
        try:
            index = json.loads(index_bytes)
        except json.JSONDecodeError as exc:
            raise EvidenceError("OCI index.json is not valid JSON") from exc
        index_digest = sha256_bytes(index_bytes)
        top_level = dedupe_manifests([
            manifest
            for manifest in index.get("manifests", [])
            if isinstance(manifest, dict)
            and (manifest.get("annotations") or {}).get("vnd.docker.reference.type")
            != "attestation-manifest"
            and (manifest.get("platform") or {}).get("os") != "unknown"
            and (manifest.get("platform") or {}).get("architecture") != "unknown"
        ])
        if args.image_digest:
            if not DIGEST_RE.match(args.image_digest):
                raise EvidenceError(f"invalid --image-digest: {args.image_digest!r}")
            if args.image_digest not in archive_digests(archive, index, index_bytes):
                raise EvidenceError(
                    f"--image-digest {args.image_digest} is not present in the OCI archive"
                )
            image_digest = args.image_digest
        elif len(top_level) == 1:
            image_digest = top_level[0]["digest"]
        else:
            # A top-level index (multiple platform manifests) is the image.
            image_digest = index_digest

        selected = []
        for platform in platforms:
            manifest = select_platform_manifest(archive, {"manifests": top_level}, platform)
            resolved = resolve_platform_manifest(archive, manifest, platform)
            verify_manifest_blob(archive, resolved)
            selected.append((platform, resolved))

        run_dir = output_root / f"{re.sub(r'[^A-Za-z0-9_.-]+', '-', args.component)}-{image_digest.split(':', 1)[1]}"
        if run_dir.exists():
            shutil.rmtree(run_dir)
        run_dir.mkdir(parents=True)

        scanner = {"name": "trivy", "version": trivy_version(args.trivy)}
        platform_records: dict[str, Any] = {}
        for platform, manifest in selected:
            slug = platform_slug(platform)
            sbom_path = run_dir / f"sbom-{slug}.cdx.json"
            sbom_info = generate_sbom(args.trivy, archive_path, platform, sbom_path)
            sbom_info.update(file_record(sbom_path, run_dir))
            platform_records[platform] = {
                "manifestDigest": manifest["digest"],
                "manifestSize": manifest["size"],
                "sbom": sbom_info,
            }

        scan_source = Path(args.scan_report)
        if not scan_source.is_file():
            raise EvidenceError(f"scan report not found: {scan_source}")
        try:
            scan_document = json.loads(scan_source.read_text(encoding="utf-8"))
        except json.JSONDecodeError as exc:
            raise EvidenceError(f"scan report is not valid JSON: {scan_source}") from exc
        if not isinstance(scan_document, dict):
            raise EvidenceError(f"scan report is not a JSON object: {scan_source}")

        scan_path = run_dir / f"scan-{platform_slug(args.scan_platform)}.json"
        shutil.copyfile(scan_source, scan_path)
        scan_info = {
            "platform": args.scan_platform,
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


def verify(args: argparse.Namespace) -> int:
    evidence_path = Path(args.evidence)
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
    check_record(base, scan, "scan report")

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
    generator.add_argument("--scan-report", required=True, help="Trivy JSON report for the gated platform")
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
    except EvidenceError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
