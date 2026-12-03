#!/usr/bin/env python3
"""Select the release lane, bind the tested OCI archives, and publish by digest."""

import argparse
import hashlib
import importlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile


security_evidence = importlib.import_module("image-security-evidence")
COMPONENTS = {
    "server": {"linux/amd64", "linux/arm64"},
    "web": {"linux/amd64", "linux/arm64"},
    "code-sandbox": {"linux/amd64"},
}
CANONICAL_REPO = "easyshell-ai/easyshell"
GHCR = f"ghcr.io/{CANONICAL_REPO}/easyshell-"
HUB = "docker.io/laolupaojiao/easyshell-"
FIXED_TAG = r"2\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)"
CANDIDATE_TAG = r"[0-9]+\.[0-9]+\.[0-9]+(?:[.-][A-Za-z0-9_.-]+)?"
DIGEST = r"sha256:[0-9a-f]{64}"
BUNDLE_ASSETS = ("easyshell-deploy.tar.gz", "install.sh", "SHA256SUMS")


def mode(env, event):
    event_name = env["GITHUB_EVENT_NAME"]
    ref = env["GITHUB_REF"]
    if event_name == "workflow_dispatch":
        version = env.get("CANDIDATE_VERSION", "").removeprefix("v")
        if len(version) > 128 or not re.fullmatch(CANDIDATE_TAG, version):
            raise ValueError("a fixed candidate version is required")
        return ("build-only" if env.get("BUILD_ONLY") == "true" else "candidate"), version

    tag = re.fullmatch(rf"refs/tags/v({FIXED_TAG})", ref)
    if (event_name == "push" and tag and env["GITHUB_REPOSITORY"] == CANONICAL_REPO
            and event.get("ref") == ref and event.get("created") is True
            and event.get("deleted") is False and event.get("forced") is False):
        return "release", tag[1]
    raise ValueError("publication requires creation of a fixed v2.x.y tag in the canonical repository")


def source():
    return {
        "gitCommit": os.environ["GITHUB_SHA"],
        "gitRef": os.environ["GITHUB_REF"],
        "workflowRunId": os.environ["GITHUB_RUN_ID"],
    }


def load_images(root, version):
    actual = {path.name for path in root.iterdir()}
    if actual != {f"image-{name}" for name in COMPONENTS}:
        raise ValueError("incomplete or unexpected OCI artifact set")
    build = {"version": version, "source": source(), "images": {}}
    records = {}
    for component, platforms in COMPONENTS.items():
        directory = root / f"image-{component}"
        archive = directory / "image.tar"
        evidence, = sorted(directory.glob("security-evidence/*/evidence.json"))
        content = evidence.read_bytes()
        doc = security_evidence.read_evidence(evidence)
        digest = doc.get("imageDigest", "")
        archive_hash = security_evidence.sha256_file(archive)
        if (doc.get("component") != component or not re.fullmatch(DIGEST, digest)
                or set(doc["platforms"]) != platforms or doc.get("source") != build["source"]
                or doc["scan"]["platform"] != "linux/amd64"
                or doc["archive"]["sha256"] != archive_hash):
            raise ValueError(f"incorrect source, archive or evidence for {component}")
        build["images"][component] = {
            "digest": digest,
            "archiveSha256": archive_hash,
            "evidenceSha256": hashlib.sha256(content).hexdigest(),
        }
        records[component] = (archive, evidence)
    return build, records


def registry_digest(ref, *, local=False, missing_ok=False):
    command = ["skopeo", "inspect", "--raw"]
    if local:
        command.append("--tls-verify=false")
    result = subprocess.run([*command, f"docker://{ref}"], capture_output=True)
    if result.returncode:
        error = result.stderr.decode(errors="replace")
        # Fail closed on authentication, availability, and other ambiguous errors.
        if missing_ok and re.search(r"(?:manifest unknown|name unknown)(?:\b|$)", error, re.I):
            return None
        raise ValueError(f"cannot inspect {ref}: {error.strip()}")
    return "sha256:" + hashlib.sha256(result.stdout).hexdigest()


def copy(source_ref, destination, *, local=False):
    command = ["skopeo", "copy", "--all", "--preserve-digests", "--retry-times", "3"]
    if local:
        command.append("--dest-tls-verify=false")
    subprocess.run([*command, source_ref, f"docker://{destination}"], check=True)


def stage(archive, reference, digest):
    copy(f"oci-archive:{archive}", reference, local=True)
    if registry_digest(reference, local=True) != digest:
        raise ValueError(f"published manifest changed when importing {archive}")
    return f"{reference.rsplit(':', 1)[0]}@{digest}"


def assert_current_tag(version):
    ref = f"refs/tags/v{version}"
    rows = subprocess.check_output(
        ["git", "ls-remote", "--exit-code", "origin", ref, ref + "^{}"], text=True,
    ).splitlines()
    mapping = dict(line.split("\t")[::-1] for line in rows)
    if mapping.get(ref + "^{}", mapping.get(ref)) != os.environ["GITHUB_SHA"]:
        raise ValueError("release tag has moved or does not point to this workflow's commit")


def release_version():
    lane, version = mode(os.environ, json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text()))
    if lane != "release":
        raise ValueError("only a matching new release tag can publish")
    return version


def publish(root, proof_path):
    version = release_version()
    build, records = load_images(root, version)
    if json.loads(proof_path.read_text()) != build:
        raise ValueError("OCI artifacts do not match the same-run Compose-verified release set")
    assert_current_tag(version)

    repositories = {name: (GHCR + name, HUB + name) for name in COMPONENTS}
    targets = {
        repo: (f"{repo}:{version}", build["images"][name]["digest"])
        for name, repos in repositories.items() for repo in repos
    }
    # Check every fixed tag before changing any; identical tags may be resumed after a partial push.
    existing = {tag: registry_digest(tag, missing_ok=True) for tag, _ in targets.values()}
    for tag, digest in targets.values():
        if existing[tag] not in (None, digest):
            raise ValueError(f"refusing to overwrite an existing version: {tag}")

    for component, repos in repositories.items():
        archive, _ = records[component]
        for repo in repos:
            tag, _ = targets[repo]
            if existing[tag] is None:
                copy(f"oci-archive:{archive}", tag)
    verified = {tag: registry_digest(tag) for tag, _ in targets.values()}
    for tag, digest in targets.values():
        if verified[tag] != digest:
            raise ValueError(f"fixed tag verification failed: {tag}")
    assert_current_tag(version)

    for name, repos in repositories.items():
        _, evidence = records[name]
        tags = [targets[repo][0] for repo in repos]
        security_evidence.verify(argparse.Namespace(
            evidence=str(evidence),
            tag_digest=[f"{tag}={verified[tag]}" for tag in tags],
        ))


def gh(*args):
    return subprocess.check_output(["gh", *args])


def publish_bundle(directory):
    version = release_version()
    tag = f"v{version}"
    assert_current_tag(version)
    expected = {name: security_evidence.sha256_file(directory / name) for name in BUNDLE_ASSETS}
    checksums = "".join(f"{expected[name].removeprefix('sha256:')}  {name}\n" for name in BUNDLE_ASSETS[:-1])
    if (directory / "SHA256SUMS").read_text() != checksums:
        raise ValueError("deployment asset checksums do not match the bundle")

    # Use the authenticated list endpoint so drafts are visible and access errors fail closed.
    endpoint = f"repos/{CANONICAL_REPO}/releases"
    def release_ids():
        return gh("api", "--paginate", f"{endpoint}?per_page=100", "--jq",
                  f'.[] | select(.tag_name == "{tag}") | .id').splitlines()

    matches = release_ids()
    if not matches:
        gh("release", "create", tag, "--repo", CANONICAL_REPO, "--verify-tag", "--draft", "--title", f"EasyShell {tag}",
           "--notes", f"EasyShell {tag}. See SECURITY.md for the Lite trust model and deployment limits.")
        matches = release_ids()
    if len(matches) != 1 or not matches[0].isdigit():
        raise ValueError(f"cannot identify a unique GitHub release for {tag}")

    def release_state():
        state = json.loads(gh("api", f"{endpoint}/{matches[0].decode('ascii')}"))
        if state["tag_name"] != tag or state["prerelease"]:
            raise ValueError(f"unexpected release state for {tag}")
        return state

    state = release_state()
    draft = state["draft"]
    names = {asset["name"] for asset in state["assets"]}
    if len(names) != len(state["assets"]) or not names <= expected.keys() or (not draft and names != expected.keys()):
        raise ValueError(f"unexpected asset set for {tag}")
    for asset in state["assets"]:
        if asset["state"] == "uploaded":
            continue
        if not draft or asset["state"] != "starter" or asset["size"] != 0:
            raise ValueError(f"unexpected asset state for {tag}: {asset['name']}")
        latest = release_state()
        if not latest["draft"] or asset not in latest["assets"]:
            raise ValueError(f"draft asset changed during recovery for {tag}: {asset['name']}")
        gh("api", "--method", "DELETE", f"{endpoint}/assets/{int(asset['id'])}")
        names.remove(asset["name"])
    for name in BUNDLE_ASSETS:
        if name not in names:
            gh("release", "upload", tag, "--repo", CANONICAL_REPO, str(directory / name))

    state = release_state()
    if (state["draft"] != draft or sorted(asset["name"] for asset in state["assets"]) != sorted(expected)
            or any(asset["state"] != "uploaded" for asset in state["assets"])):
        raise ValueError(f"GitHub release asset set changed for {tag}")
    with tempfile.TemporaryDirectory(prefix="verify-release-assets-", dir=directory) as tmp:
        gh("release", "download", tag, "--repo", CANONICAL_REPO, "--pattern", "*", "--dir", tmp)
        received = {path.name: security_evidence.sha256_file(path) for path in Path(tmp).iterdir()}
        if received != expected:
            raise ValueError(f"downloaded GitHub release assets do not match {tag}")
    assert_current_tag(version)
    if draft:
        # Installer discovery is ordered by version; do not move GitHub's Latest badge.
        gh("release", "edit", tag, "--repo", CANONICAL_REPO, "--verify-tag", "--draft=false", "--latest=false")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    subcommands = parser.add_subparsers(dest="command", required=True)
    subcommands.add_parser("mode")
    publisher = subcommands.add_parser("publish")
    publisher.add_argument("images", type=Path)
    publisher.add_argument("proof", type=Path)
    bundle = subcommands.add_parser("publish-bundle")
    bundle.add_argument("assets", type=Path)
    args = parser.parse_args()
    try:
        if args.command == "mode":
            lane, version = mode(os.environ, json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text()))
            with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
                print(f"mode={lane}\nversion={version}", file=output)
        elif args.command == "publish-bundle":
            publish_bundle(args.assets)
        else:
            publish(args.images, args.proof)
    except (ValueError, KeyError, OSError, security_evidence.EvidenceError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
