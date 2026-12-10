#!/usr/bin/env python3
"""Verify and replace only the Web image in the already published EasyShell 2.0.6."""

import argparse
import hashlib
import importlib
import json
import os
from pathlib import Path
import re
import secrets
import tempfile


release = importlib.import_module("release-images")
compose = importlib.import_module("verify-release-compose")
security = importlib.import_module("image-security-evidence")

VERSION = "2.0.6"
ORIGINAL_COMMIT = "51f5bbd35f554c82100ccbc8b60653d26b027940"
ORIGINAL_PROOF = "sha256:8e39948aba77e75b933677adb7f90a32a347165ca78c497deae41068ac6f2cc1"


def original_release(path):
    if security.sha256_file(path) != ORIGINAL_PROOF:
        raise ValueError("the original verified 2.0.6 release proof did not match")
    return json.loads(path.read_text())


def candidate(original, web):
    archive = web / "image.tar"
    evidence, = sorted(web.glob("security-evidence/*/evidence.json"))
    doc = security.read_evidence(evidence)
    digest = doc.get("imageDigest", "")
    archive_hash = security.sha256_file(archive)
    source = release.source()
    if (doc.get("component") != "web"
            or not re.fullmatch(release.DIGEST, digest)
            or set(doc["platforms"]) != release.COMPONENTS["web"]
            or doc.get("source") != source
            or doc["scan"]["platform"] != "linux/amd64"
            or doc["archive"]["sha256"] != archive_hash):
        raise ValueError("Web archive or security evidence does not belong to this run")
    proof = {
        "version": VERSION,
        "source": source,
        "images": {
            name: {
                **record,
                "source": original["source"],
            }
            for name, record in original["images"].items() if name != "web"
        },
    }
    proof["images"]["web"] = {
        "digest": digest,
        "archiveSha256": archive_hash,
        "evidenceSha256": hashlib.sha256(evidence.read_bytes()).hexdigest(),
    }
    return proof, archive, evidence


def verify_compose(original, proof, archive):
    compose.run("git", "-C", str(compose.ROOT), "fetch", "--no-tags", "--depth=1", "origin", ORIGINAL_COMMIT)
    if compose.run("git", "-C", str(compose.ROOT), "rev-parse", "FETCH_HEAD").decode().strip() != ORIGINAL_COMMIT:
        raise ValueError("the original 2.0.6 source commit did not match")
    pinned = {
        name: f"{release.HUB}{name}:{VERSION}@{record['digest']}"
        for name, record in original["images"].items()
    }
    nonce = secrets.token_hex(8)
    with tempfile.TemporaryDirectory(prefix="es-web-repair-", dir=os.environ["RUNNER_TEMP"]) as temp, \
            compose.registry(f"es-web-repair-registry-{nonce}") as address:
        root = Path(temp)
        images = {
            **pinned,
            "web": release.stage(archive, f"{address}/easyshell-web:candidate", proof["images"]["web"]["digest"]),
        }
        fresh = f"es-web-repair-fresh-{nonce}"
        compose.exercise(fresh, compose.prepare(root / "fresh", fresh, images))
        upgrade = f"es-web-repair-upgrade-{nonce}"
        compose.exercise(
            upgrade,
            compose.prepare(root / "target", upgrade, images),
            compose.prepare(root / "original", upgrade, pinned, ORIGINAL_COMMIT),
            base_version=VERSION,
            base_schema="1.2.68",
        )


def publish(original, proof, archive, evidence):
    release.assert_repair_commit_on_main()
    web_digest = proof["images"]["web"]["digest"]
    previous_web = original["images"]["web"]["digest"]
    targets = [f"{registry}web:{VERSION}" for registry in (release.GHCR, release.HUB)]
    old_web = {target: release.registry_digest(target) for target in targets}
    if any(digest not in {previous_web, web_digest} for digest in old_web.values()):
        raise ValueError("a Web tag has changed since the original 2.0.6 release")

    unchanged = {
        f"{registry}{name}:{VERSION}": record["digest"]
        for registry in (release.GHCR, release.HUB)
        for name, record in original["images"].items() if name != "web"
    }
    for tag, digest in unchanged.items():
        if release.registry_digest(tag) != digest:
            raise ValueError(f"unexpected change to an existing non-Web image: {tag}")

    for target, existing in old_web.items():
        if existing != web_digest:
            release.copy(f"oci-archive:{archive}", target)
    verified = {target: release.registry_digest(target) for target in targets}
    security.verify(argparse.Namespace(
        evidence=str(evidence),
        tag_digest=[f"{target}={digest}" for target, digest in verified.items()],
    ))
    for tag, digest in unchanged.items():
        if release.registry_digest(tag) != digest:
            raise ValueError(f"a non-Web image changed during publication: {tag}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("verify", "publish"))
    parser.add_argument("original_proof", type=Path)
    parser.add_argument("web", type=Path)
    parser.add_argument("verified_proof", type=Path)
    args = parser.parse_args()
    if (os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted"
            or os.environ.get("RUNNER_ARCH") != "X64" or release.repair_version() != VERSION):
        parser.error("requires the confirmed 2.0.6 repair from a GitHub-hosted amd64 main run")
    original = original_release(args.original_proof)
    proof, archive, evidence = candidate(original, args.web)
    if args.action == "verify":
        verify_compose(original, proof, archive)
        args.verified_proof.write_text(json.dumps(proof, indent=2) + "\n")
    else:
        if json.loads(args.verified_proof.read_text()) != proof:
            raise ValueError("the Web artifact does not match the same-run Compose proof")
        publish(original, proof, archive, evidence)


if __name__ == "__main__":
    main()
