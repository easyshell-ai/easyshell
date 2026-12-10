#!/usr/bin/env python3
"""Rehearse and publish only the reviewed Server repair to existing 2.0.6 assets."""

import argparse
import gzip
import importlib
import io
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import tarfile
import tempfile


release = importlib.import_module("release-images")
compose = importlib.import_module("verify-release-compose")
security = importlib.import_module("image-security-evidence")

VERSION = "2.0.6"
TAG = f"v{VERSION}"
ORIGINAL_COMMIT = "51f5bbd35f554c82100ccbc8b60653d26b027940"
ORIGINAL_TAG = "d80a5733ed84639bc08b0d885e1ddcf4d6a0e098"
BASELINE_COMMIT = "4c16280f4ae188ed2b300fd350dc3c301670a60d"
BASELINE_SERVER_DIGEST = "sha256:5c8bd02f38049ec1c83aa355d2fe98c46dff9c6d26e28f26a872a77cd0e12ba3"
CANDIDATE_REF = "refs/heads/repair-server-206-source"
# The reviewed reconnect and heartbeat patches sit directly on the published P0 Server source.
APPROVED_CANDIDATE = "ad5e9f3ca0eca28ee3b9b8fdd95643146f1cecc5"
ARCHITECTURES = {"amd64": "X64", "arm64": "ARM64"}
REGISTRIES = (release.GHCR, release.HUB)
ASSET_HASHES = {
    "easyshell-deploy.tar.gz": "sha256:4c2ab8b9372c739b59ddce656fa1bcf1c66a1755bee3afb803b61038edc2a9c1",
    "install.sh": "sha256:d9e655617330b1f3920b287f0fbea771b1174476f7b80179b993c78e0889edca",
    "SHA256SUMS": "sha256:9fe900ff7be11731ae993e914d4097d9839ab1d2f58282cf44084893ea66f416",
}
PROOF_MEMBER = "easyshell/verified-release-set.json"
RELEASE_ENDPOINT = f"repos/{release.CANONICAL_REPO}/releases"


def require_job(arch):
    expected = {
        "GITHUB_ACTIONS": "true",
        "GITHUB_EVENT_NAME": "workflow_dispatch",
        "GITHUB_REPOSITORY": release.CANONICAL_REPO,
        "GITHUB_REF": "refs/heads/main",
        "RUNNER_ENVIRONMENT": "github-hosted",
        "RUNNER_ARCH": ARCHITECTURES[arch],
    }
    if any(os.environ.get(key) != value for key, value in expected.items()):
        raise ValueError(f"requires a GitHub-hosted {arch} dispatch from canonical main")


def approved_candidate():
    commit = os.environ.get("CANDIDATE_SHA", "")
    if not re.fullmatch(r"[0-9a-f]{40}", commit) or commit != APPROVED_CANDIDATE:
        raise ValueError("candidate must be the exact reviewed Server patch SHA in this helper")
    return commit


def export_source(destination):
    commit = approved_candidate()
    compose.run("git", "fetch", "--no-tags", "origin", CANDIDATE_REF)
    head = compose.run("git", "rev-parse", "FETCH_HEAD").decode().strip()
    patch_chain = compose.run("git", "rev-list", "--first-parent", "-n", "3", commit).decode().split()
    if head != commit or patch_chain != [commit, "2d6e7efac9485c5a8f536b362d21db9cc0c84994", BASELINE_COMMIT]:
        raise ValueError("candidate must contain the reviewed patches on the published P0 Server source")
    changed = compose.run("git", "diff", "--no-renames", "--name-only", "-z",
                          BASELINE_COMMIT, commit).decode().split("\0")[:-1]
    allowed = re.compile(r"easyshell-server/src/(?:main|test)/java/com/easyshell/server/.+\.java")
    if not changed or any(not allowed.fullmatch(path) for path in changed):
        raise ValueError("candidate must change only Server application Java and tests")
    destination.mkdir()
    compose.run("git", "archive", "--format=tar", f"--output={destination / 'source.tar'}", commit)
    compose.run("tar", "-xf", str(destination / "source.tar"), "-C", str(destination))
    (destination / "source.tar").unlink()
    epoch = compose.run("git", "show", "-s", "--format=%ct", commit).decode().strip()
    with Path(os.environ["GITHUB_OUTPUT"]).open("a") as output:
        print(f"commit={commit}\nref={CANDIDATE_REF}\nepoch={epoch}", file=output)


def release_assets(root):
    return root / "baseline" / "deploy"


def baseline(root):
    assets = release_assets(root)
    if {name: security.sha256_file(assets / name) for name in ASSET_HASHES} != ASSET_HASHES:
        raise ValueError("release assets do not match the published Server repair from run 48521104455")
    with tarfile.open(assets / "easyshell-deploy.tar.gz", "r:gz") as bundle:
        proof = bundle.extractfile(PROOF_MEMBER).read()
        if (bundle.extractfile("easyshell/VERSION").read() != b"2.0.6\n"
                or bundle.extractfile("easyshell/install.sh").read() != (assets / "install.sh").read_bytes()
                or json.loads(proof) != json.loads((root / "baseline/verified-release-set.json").read_bytes())):
            raise ValueError("the existing bundle and its verified image set do not match")
    parsed = json.loads(proof)
    if (parsed["images"]["server"]["digest"] != BASELINE_SERVER_DIGEST
            or parsed["images"]["server"]["source"]["gitCommit"] != BASELINE_COMMIT):
        raise ValueError("the previous Server is not the approved rollback baseline")
    return parsed


def candidate(root, previous):
    image = root / "image-server"
    archive = image / "image.tar"
    archive_hash = security.sha256_file(archive)
    source = {
        "gitCommit": approved_candidate(),
        "gitRef": CANDIDATE_REF,
        "workflowRunId": os.environ["GITHUB_RUN_ID"],
    }
    evidence_files = {}
    records = {}
    for arch in ARCHITECTURES:
        evidence, = (image / "security-evidence" / arch).glob("*/evidence.json")
        doc = security.read_evidence(evidence)
        if (doc["component"] != "server" or doc["source"] != source
                or set(doc["platforms"]) != release.COMPONENTS["server"]
                or doc["archive"]["sha256"] != archive_hash
                or doc["scan"]["platform"] != f"linux/{arch}"
                or any(doc["scan"]["summary"][level] != 0 for level in ("critical", "high"))):
            raise ValueError(f"incorrect Server archive, source or scan evidence for {arch}")
        evidence_files[arch] = evidence
        records[arch] = doc

    primary, arm = records["amd64"], records["arm64"]
    digest = primary["imageDigest"]
    if digest != arm["imageDigest"] or digest == previous["images"]["server"]["digest"]:
        raise ValueError("Server scans must agree on one new multi-architecture image")
    oci = security.OciArchive(archive)
    try:
        raw = oci.read("index.json")
        index = security.image_descriptors(json.loads(raw))
        descriptors = index if security.sha256_bytes(raw) == digest else [
            descriptor for descriptor in index if descriptor["digest"] == digest
        ]
        manifests = list(security.image_manifests(oci, descriptors))
        for arch in ARCHITECTURES:
            platform = f"linux/{arch}"
            descriptor, _ = security.select_platform(manifests, platform)
            _, _, config = next(item for item in manifests if item[0] == descriptor)
            labels = config["config"]["Labels"]
            if (any(doc["platforms"][platform]["manifestDigest"] != descriptor["digest"]
                    for doc in records.values())
                    or labels["org.opencontainers.image.revision"] != source["gitCommit"]
                    or labels["org.opencontainers.image.version"] != VERSION
                    or f"EASYSHELL_VERSION={VERSION}" not in config["config"]["Env"]):
                raise ValueError(f"Server image is not the reviewed {TAG} build for {platform}")
    finally:
        oci.close()

    unchanged = {
        name: {"source": previous["source"], **record}
        for name, record in previous["images"].items() if name != "server"
    }
    proof = {
        "version": VERSION,
        "source": release.source(),
        "images": {
            **unchanged,
            "server": {
                "source": source,
                "digest": digest,
                "archiveSha256": archive_hash,
                "evidenceSha256": security.sha256_file(evidence_files["amd64"]).removeprefix("sha256:"),
                "arm64EvidenceSha256": security.sha256_file(evidence_files["arm64"]).removeprefix("sha256:"),
            },
        },
    }
    return proof, archive, evidence_files


def prepare_compose(directory, project, images, bundle, arch):
    (directory / "scripts").mkdir(parents=True)
    for name in sorted(compose.BIND_FILES | {"docker-compose.yml"}):
        (directory / name).write_bytes(bundle.extractfile(f"easyshell/{name}").read())
    env = {f"EASYSHELL_{name.upper().replace('-', '_')}_IMAGE": ref for name, ref in images.items()}
    rendered = compose.compose(directory, project, directory / "docker-compose.yml",
                               "config", "--format", "json", env=env)
    config = compose.isolated(json.loads(rendered), directory, project, images, candidate=False)
    for name, service in config["services"].items():
        service["platform"] = "linux/amd64" if name == "easyshell-code-sandbox" else f"linux/{arch}"
    path = directory / "isolated.json"
    security.write_json(path, config)
    return path


def receipt(proof, arch):
    return {
        "platform": f"linux/{arch}",
        "baselineBundleSha256": ASSET_HASHES["easyshell-deploy.tar.gz"],
        "releaseSet": proof,
        "passed": ["fresh", "same-version"],
    }


def verify_compose(root, arch, output):
    previous = baseline(root)
    proof, archive, _ = candidate(root, previous)
    # The reviewed patches exclude migrations; use the same final chain
    # as the tagged source when the shared Compose helper checks Flyway.
    compose.run("git", "diff", "--exit-code", ORIGINAL_COMMIT, "--", *compose.MIGRATIONS)
    pinned = {
        name: f"{release.HUB}{name}:{VERSION}@{record['digest']}"
        for name, record in previous["images"].items()
    }
    nonce = secrets.token_hex(8)
    with tempfile.TemporaryDirectory(prefix="es-server-repair-", dir=os.environ["RUNNER_TEMP"]) as temp, \
            compose.registry(f"es-server-repair-registry-{nonce}") as address, \
            tarfile.open(release_assets(root) / "easyshell-deploy.tar.gz", "r:gz") as bundle:
        stage = Path(temp)
        staged = release.stage(archive, f"{address}/easyshell-server:candidate", proof["images"]["server"]["digest"])
        images = {**pinned, "server": staged}
        fresh = f"es-server-repair-fresh-{nonce}"
        compose.exercise(fresh, prepare_compose(stage / "fresh", fresh, images, bundle, arch))
        upgrade = f"es-server-repair-upgrade-{nonce}"
        compose.exercise(upgrade, prepare_compose(stage / "target", upgrade, images, bundle, arch),
                         prepare_compose(stage / "previous", upgrade, pinned, bundle, arch),
                         base_version=VERSION, base_schema="1.2.68")
    security.write_json(output, receipt(proof, arch))


def checked_build(root):
    previous = baseline(root)
    proof, archive, evidence = candidate(root, previous)
    for arch in ARCHITECTURES:
        path = root / f"compose/compose-{arch}.json"
        if json.loads(path.read_text()) != receipt(proof, arch):
            raise ValueError(f"same-run {arch} Compose proof does not match the Server archive")
    return previous, proof, archive, evidence


def assert_tag():
    ref = f"refs/tags/{TAG}"
    rows = compose.run("git", "ls-remote", "--exit-code", "origin", ref, ref + "^{}").decode().splitlines()
    if dict(row.split("\t")[::-1] for row in rows) != {ref: ORIGINAL_TAG, ref + "^{}": ORIGINAL_COMMIT}:
        raise ValueError(f"the original annotated tag {TAG} has changed")


def check_rollback_archive(archive, digest):
    if security.sha256_bytes(compose.run("skopeo", "inspect", "--raw", f"oci-archive:{archive}")) != digest:
        raise ValueError("rollback OCI archive did not preserve the old Server digest")


def retain_rollback(root, output):
    previous, _, _, _ = checked_build(root)
    old_digest = previous["images"]["server"]["digest"]
    source = f"{release.HUB}server@{old_digest}"
    shutil.copytree(release_assets(root), output / "deploy")
    archive = output / "server-previous.tar"
    compose.run("skopeo", "copy", "--all", "--preserve-digests", "--retry-times", "3",
                f"docker://{source}", f"oci-archive:{archive}")
    check_rollback_archive(archive, old_digest)
    security.write_json(output / "rollback.json", {
        "serverDigest": old_digest,
        "source": source,
        "archiveSha256": security.sha256_file(archive),
        "deploymentAssets": ASSET_HASHES,
    })


def package_assets(assets, proof, output):
    output.mkdir(parents=True)
    shutil.copy2(assets / "install.sh", output)
    archive_name = "easyshell-deploy.tar.gz"
    proof_bytes = (json.dumps(proof, indent=2, sort_keys=True) + "\n").encode()
    with tarfile.open(assets / archive_name, "r:gz") as old, \
            (output / archive_name).open("wb") as handle, \
            gzip.GzipFile(filename="", mode="wb", mtime=0, fileobj=handle) as gz, \
            tarfile.open(fileobj=gz, mode="w") as new:
        for member in old:
            if member.name == PROOF_MEMBER:
                member.size = len(proof_bytes)
                new.addfile(member, io.BytesIO(proof_bytes))
            else:
                new.addfile(member, old.extractfile(member) if member.isfile() else None)
    (output / "SHA256SUMS").write_text(
        "".join(f"{security.sha256_file(output / name).split(':')[1]}  {name}\n"
                for name in (archive_name, "install.sh"))
    )
    return {name: security.sha256_file(output / name) for name in ASSET_HASHES}


def release_state():
    state = json.loads(release.gh("api", f"{RELEASE_ENDPOINT}/tags/{TAG}"))
    assets = {asset["name"]: asset for asset in state["assets"]}
    if (state["tag_name"] != TAG or state["draft"] or state["prerelease"] or state.get("immutable")
            or len(assets) != len(state["assets"]) or set(assets) - ASSET_HASHES.keys()):
        raise ValueError(f"unexpected public release or asset set for {TAG}")
    return state["id"], assets


def inspect_assets(desired, *, resumable=False, final=False):
    state = release_state()
    uploaded = {}
    with tempfile.TemporaryDirectory(prefix="es-repair-assets-", dir=os.environ["RUNNER_TEMP"]) as path:
        for name, old_hash in ASSET_HASHES.items():
            asset = state[1].get(name)
            if asset and asset["state"] == "uploaded":
                release.gh("release", "download", TAG, "--repo", release.CANONICAL_REPO,
                           "--pattern", name, "--dir", path)
                actual = security.sha256_file(Path(path) / name)
                allowed = {desired[name]} if final else {old_hash, desired[name]} if resumable else {old_hash}
                if actual not in allowed:
                    raise ValueError(f"unexpected {TAG} release asset contents: {name}")
                uploaded[name] = actual
            elif (not resumable or final or name == "install.sh"
                  or (asset and (asset["state"] != "starter" or asset["size"] != 0))):
                raise ValueError(f"missing or incomplete {TAG} release asset: {name}")
    return state, uploaded


def replace_assets(package, hashes, initial, uploaded):
    release_id, assets = initial
    for name in ("easyshell-deploy.tar.gz", "SHA256SUMS"):
        if uploaded.get(name) == hashes[name]:
            continue
        current_id, current = release_state()
        if current_id != release_id or current.get(name) != assets.get(name):
            raise ValueError(f"{TAG} release asset changed before replacement: {name}")
        asset = current.get(name)
        args = ["--clobber"] if asset else []
        if asset and asset["state"] == "starter":
            release.gh("api", "--method", "DELETE", f"{RELEASE_ENDPOINT}/assets/{int(asset['id'])}")
            args = []
        release.gh("release", "upload", TAG, "--repo", release.CANONICAL_REPO, *args, str(package / name))
    final, _ = inspect_assets(hashes, final=True)
    if final[0] != release_id or final[1]["install.sh"] != assets["install.sh"]:
        raise ValueError("release identity or unchanged installer asset changed during publication")


def publish(root, rollback, output):
    if os.environ.get("SERVER_REPAIR_CONFIRMATION") != "REPLACE v2.0.6 SERVER":
        raise ValueError("explicit Server-only confirmation is required")
    release.assert_repair_commit_on_main()
    assert_tag()
    previous, proof, archive, evidence = checked_build(root)
    old_digest = previous["images"]["server"]["digest"]
    check_rollback_archive(rollback / "server-previous.tar", old_digest)
    digest = proof["images"]["server"]["digest"]
    targets = {f"{registry}server:{VERSION}": release.registry_digest(f"{registry}server:{VERSION}")
               for registry in REGISTRIES}
    if any(existing not in {old_digest, digest} for existing in targets.values()):
        raise ValueError("a Server tag moved outside the approved old/new digest pair")
    unchanged = {
        f"{registry}{name}:{VERSION}": record["digest"]
        for registry in REGISTRIES
        for name, record in previous["images"].items() if name != "server"
    }
    unchanged.update({f"{registry}server@{old_digest}": old_digest for registry in REGISTRIES})
    latest = {f"{registry}{name}:latest": release.registry_digest(f"{registry}{name}:latest", missing_ok=True)
              for registry in REGISTRIES for name in release.COMPONENTS}

    def assert_unchanged():
        for ref, expected in unchanged.items():
            if release.registry_digest(ref) != expected:
                raise ValueError(f"unexpected change to immutable rollback or non-Server reference: {ref}")
        for ref, expected in latest.items():
            if release.registry_digest(ref, missing_ok=True) != expected:
                raise ValueError(f"latest tag changed during Server repair: {ref}")

    assert_unchanged()
    package = output / "deploy"
    hashes = package_assets(release_assets(root), proof, package)
    initial, uploaded = inspect_assets(hashes, resumable=all(value == digest for value in targets.values()))
    for target, existing in targets.items():
        if existing != digest:
            release.copy(f"oci-archive:{archive}", target)
    verified = {target: release.registry_digest(target) for target in targets}
    shutil.copytree(root / "image-server/security-evidence", output / "security-evidence")
    for path in evidence.values():
        published = output / "published-security-evidence" / path.parent.parent.name / path.parent.name
        shutil.copytree(path.parent, published)
        security.verify(argparse.Namespace(
            evidence=str(published / "evidence.json"),
            tag_digest=[f"{target}={value}" for target, value in verified.items()],
        ))
    assert_unchanged()
    assert_tag()
    replace_assets(package, hashes, initial, uploaded)
    assert_unchanged()
    assert_tag()
    if {target: release.registry_digest(target) for target in targets} != verified:
        raise ValueError("a Server tag changed during deployment asset replacement")
    shutil.copytree(root / "compose", output / "compose")
    security.write_json(output / "verified-release-set.json", proof)
    security.write_json(output / "publication.json", {
        "updated": verified,
        "unchanged": {**unchanged, **latest},
        "deploymentAssets": hashes,
        "rollbackRunId": os.environ["GITHUB_RUN_ID"],
    })


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    for name in ("source", "baseline", "verify", "rollback", "publish"):
        actions.add_parser(name).add_argument("directory", type=Path)
    actions.choices["verify"].add_argument("arch", choices=ARCHITECTURES)
    actions.choices["verify"].add_argument("output", type=Path)
    actions.choices["rollback"].add_argument("output", type=Path)
    actions.choices["publish"].add_argument("rollback", type=Path)
    actions.choices["publish"].add_argument("output", type=Path)
    args = parser.parse_args()
    if args.action == "baseline":
        baseline(args.directory)
        return
    require_job(args.arch if args.action == "verify" else "amd64")
    if args.action == "source":
        export_source(args.directory)
    elif args.action == "verify":
        verify_compose(args.directory, args.arch, args.output)
    elif args.action == "rollback":
        retain_rollback(args.directory, args.output)
    else:
        publish(args.directory, args.rollback, args.output)


if __name__ == "__main__":
    main()
