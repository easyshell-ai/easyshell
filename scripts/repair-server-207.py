#!/usr/bin/env python3
"""Replace the Server validator in the two published 2.0.7 runtime images."""

import gzip
import hashlib
import importlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import zipfile


delivery = importlib.import_module("verify-release-compose")
release = delivery.images
run = delivery.run
ROOT = delivery.ROOT
TAG = "v2.0.7"
VERSION = "2.0.7"
BASE_COMMIT = "c8cd23e3ff09e63293ca39aa81e497b047de6143"
BASE_RUN = "48546276888"
ORIGINAL = {
    "server": "sha256:d4977ef9be051149b5d4f13508dabcd7c7c2b4d87fe2ff07e7a12341afd38347",
    "web": "sha256:ac9ca6f6053e49f500483e8d58d1018e8513d08e67014500050a8aeac64eacb3",
    "code-sandbox": "sha256:28bfce632fdaf3792b966fafb60d9213fd85ed50b750a020c8b69d8234adc5fb",
}
BASE_PLATFORM = {
    "amd64": "sha256:4aeaa0a1cb2c3d2de1a40e7f2b92f158c73e149957c6a4da1c272a4e6715de0e",
    "arm64": "sha256:e27dd90cbaf4759b47e355d285c884862845a20e4b1c8cf1f4fe7820bfc44f2e",
}
AGENT_DIGESTS = {
    "amd64": "403a6d085d0c938e7b8080105f56457e39952bb9e6ac752f7c04cfa62f65e6d4",
    "arm64": "4e4c1f6a1af84a25ada5bbc47c82f86aecaa1e6e5522689861159f4d648ee065",
}
ASSETS = {
    "easyshell-deploy.tar.gz": "sha256:8ab1523a70bc8929da5b8c0ffd568a63050388408fcaeb79e56f0bc95b655875",
    "install.sh": "sha256:d9e655617330b1f3920b287f0fbea771b1174476f7b80179b993c78e0889edca",
    "SHA256SUMS": "sha256:80413cfd78c3e0c425d814d19132cb2d9d626880e583b621574595a11fda0c5b",
}
CLASS = "com/easyshell/server/service/provision/HostAgentArtifacts"
PROOF_MEMBER = "easyshell/verified-release-set.json"
REPO = release.CANONICAL_REPO
HUB = release.HUB + "server"
GHCR = release.GHCR + "server"
ENDPOINT = f"repos/{REPO}/releases"


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def gh(*args):
    return run("gh", *args)


def candidate_identity():
    if os.environ["GITHUB_REF"] != "refs/heads/ops/repair-agent-bootstrap-207" or os.environ["GITHUB_REPOSITORY"] != REPO:
        raise ValueError("run the repair only from its canonical operations branch")
    head = run("git", "rev-parse", "HEAD").decode().strip()
    source = run("git", "rev-parse", "HEAD^").decode().strip()
    if head != os.environ["GITHUB_SHA"] or run("git", "rev-parse", "HEAD^^").decode().strip() != BASE_COMMIT:
        raise ValueError("expected the reviewed source patch directly on the original release")
    return source, "repair-207-" + os.environ["GITHUB_RUN_ID"]


def patch_jar(original, output):
    entry = f"BOOT-INF/classes/{CLASS}.class"
    with zipfile.ZipFile(original) as base, tempfile.TemporaryDirectory(dir=original.parent) as temp:
        build = Path(temp)
        expected = b"go1\\.26\\.[0-9]+"
        if expected not in base.read(entry):
            raise ValueError("original validator does not contain the expected Go version rule")
        for name in base.namelist():
            if name.startswith("BOOT-INF/classes/") or re.fullmatch(r"BOOT-INF/lib/[^/]+\.jar", name):
                base.extract(name, build)
        run("javac", "--release", "17", "-classpath",
            f"{build}/BOOT-INF/classes:{build}/BOOT-INF/lib/*", "-d", str(build),
            str(ROOT / f"easyshell-server/src/main/java/{CLASS}.java"))
        patched = (build / f"{CLASS}.class").read_bytes()
        if b"go1\\.(?:26|27)\\.[0-9]+" not in patched:
            raise ValueError("compiled validator does not accept the expected Go toolchain versions")
        with zipfile.ZipFile(output, "w") as target:
            for member in base.infolist():
                with (io.BytesIO(patched) if member.filename == entry else base.open(member)) as data:
                    with target.open(member, "w") as destination:
                        shutil.copyfileobj(data, destination)


def manifest(ref):
    return json.loads(run("docker", "buildx", "imagetools", "inspect", "--raw", ref))


def index_digest(ref):
    digest = run("docker", "buildx", "imagetools", "inspect", "--format", "{{.Manifest.Digest}}", ref).decode().strip()
    if not re.fullmatch(release.DIGEST, digest):
        raise ValueError(f"invalid registry digest for {ref}")
    return digest


def verify(arch, receipt_path):
    delivery.require_native_runner(arch)
    source, tag = candidate_identity()
    base = f"{GHCR}@{BASE_PLATFORM[arch]}"
    target = f"{GHCR}:{tag}-{arch}"
    run("docker", "pull", "--platform", f"linux/{arch}", base)
    with tempfile.TemporaryDirectory(dir=os.environ["RUNNER_TEMP"]) as temp:
        state = Path(temp)
        context = state / "context"
        context.mkdir()
        original = state / "original.jar"
        container = run("docker", "create", "--platform", f"linux/{arch}", base).decode().strip()
        try:
            run("docker", "cp", f"{container}:/opt/easyshell/app.jar", str(original))
        finally:
            run("docker", "rm", "-v", container)
        jar = context / "app.jar"
        patch_jar(original, jar)
        (context / "Dockerfile").write_text(
            f"FROM {base}\n"
            "COPY --chown=10001:10001 --chmod=644 app.jar /opt/easyshell/app.jar\n"
            f"LABEL org.opencontainers.image.revision={source}\n"
        )
        subprocess.run(["docker", "build", "--platform", f"linux/{arch}", "--provenance=false",
                        "-t", target, str(context)], check=True)
        subprocess.run(["docker", "push", target], check=True)
        digest = index_digest(target)
        pinned_server = f"{GHCR}@{digest}"
        old_layers = manifest(base)["layers"]
        new_layers = manifest(pinned_server)["layers"]
        if len(new_layers) != len(old_layers) + 1 or [
            (layer["digest"], layer["size"]) for layer in new_layers[:-1]
        ] != [(layer["digest"], layer["size"]) for layer in old_layers]:
            raise ValueError("the repaired image must retain all original layers and add only the Server JAR")
        pinned = {name: f"{release.GHCR}{name}@{value}" for name, value in ORIGINAL.items()}
        pinned["server"] = pinned_server
        project = f"es-repair-207-{os.environ['GITHUB_RUN_ID']}-{arch}"
        config = delivery.prepare(state / "compose", project, pinned, arch=arch)
        delivery.exercise(project, config, agent_digests=AGENT_DIGESTS)
        receipt_path.write_text(json.dumps({
            "arch": arch,
            "base": BASE_PLATFORM[arch],
            "revision": source,
            "server": digest,
            "jarSha256": sha256(jar),
            "agentSha256": AGENT_DIGESTS,
            "runId": os.environ["GITHUB_RUN_ID"],
        }) + "\n")


def package(root, repair):
    previous, current = root / "previous", root / "deployment"
    previous.mkdir(exist_ok=True)
    current.mkdir(exist_ok=True)
    gh("run", "download", BASE_RUN, "--repo", REPO, "--name", f"easyshell-deploy-{BASE_RUN}", "--dir", str(previous))
    for name, expected in ASSETS.items():
        if "sha256:" + sha256(previous / name) != expected:
            raise ValueError(f"original release asset changed: {name}")
    archive = "easyshell-deploy.tar.gz"
    with tarfile.open(previous / archive, "r:gz") as old, (current / archive).open("wb") as output, \
            gzip.GzipFile(filename="", fileobj=output, mode="wb", mtime=0) as compressed, \
            tarfile.open(mode="w", fileobj=compressed) as new:
        for member in old:
            data = old.extractfile(member) if member.isfile() else None
            if member.name == PROOF_MEMBER:
                with data:
                    proof = json.load(data)
                if proof["source"]["gitCommit"] != BASE_COMMIT or {
                    name: image["digest"] for name, image in proof["images"].items()
                } != ORIGINAL:
                    raise ValueError("deployment proof does not describe the original release")
                proof["images"]["server"] = {"digest": repair["digest"], "repair": repair}
                data = io.BytesIO((json.dumps(proof, indent=2, sort_keys=True) + "\n").encode())
                member.size = data.getbuffer().nbytes
            new.addfile(member, data)
    (current / "SHA256SUMS").write_text(
        f"{sha256(current / archive)}  {archive}\n{ASSETS['install.sh'].removeprefix('sha256:')}  install.sh\n"
    )
    return current


def publish(root):
    source, tag = candidate_identity()
    if gh("api", f"{ENDPOINT}/latest", "--jq", ".tag_name").decode().strip() != TAG:
        raise ValueError("2.0.7 is no longer the latest stable GitHub release")
    stable = run("git", "ls-remote", "--exit-code", "origin", f"refs/tags/{TAG}^{{}}").decode().split()[0]
    if stable != BASE_COMMIT:
        raise ValueError("the original release tag moved")
    receipts = []
    for arch, base in BASE_PLATFORM.items():
        receipt = json.loads((root / f"proof-{arch}.json").read_text())
        if (receipt["arch"] != arch or receipt["base"] != base or receipt["revision"] != source
                or receipt["agentSha256"] != AGENT_DIGESTS or receipt["runId"] != os.environ["GITHUB_RUN_ID"]
                or not re.fullmatch(release.DIGEST, receipt["server"])
                or release.registry_digest(f"{GHCR}:{tag}-{arch}") != receipt["server"]):
            raise ValueError(f"invalid or stale {arch} native verification receipt")
        receipts.append(receipt)
    staged = f"{GHCR}:{tag}"
    run("docker", "buildx", "imagetools", "create", "-t", staged,
        *(f"{GHCR}@{receipt['server']}" for receipt in receipts))
    digest = release.registry_digest(staged)
    candidate = f"{GHCR}@{digest}"
    if {item["platform"]["architecture"]: item["digest"] for item in manifest(candidate)["manifests"]} != {
        receipt["arch"]: receipt["server"] for receipt in receipts
    }:
        raise ValueError("combined index does not contain exactly the two tested images")
    repair = {"digest": digest, "previousDigest": ORIGINAL["server"], "gitCommit": source,
              "workflowRunId": os.environ["GITHUB_RUN_ID"], "nativeReceipts": receipts}
    deployment = package(root, repair)
    state = json.loads(gh("api", f"{ENDPOINT}/tags/{TAG}"))
    if state["draft"] or state["prerelease"] or state.get("immutable"):
        raise ValueError("unexpected GitHub release state")
    public = {item["name"]: item["digest"] for item in state["assets"]}
    if public.get("install.sh") != ASSETS["install.sh"] or set(public) - set(ASSETS):
        raise ValueError("the release installer or asset set changed")
    hashes = {name: "sha256:" + sha256(deployment / name) for name in ASSETS if name != "install.sh"}
    for name, expected in hashes.items():
        if public.get(name) not in (ASSETS[name], expected, None):
            raise ValueError(f"unexpected public asset version: {name}")

    targets = [f"{GHCR}:{VERSION}", f"{HUB}:{VERSION}", f"{HUB}:latest"]
    old = ORIGINAL["server"]
    unchanged = {f"{registry}{component}:{VERSION}": ORIGINAL[component]
                 for registry in (release.GHCR, release.HUB) for component in ("web", "code-sandbox")}
    unchanged.update({f"{release.HUB}{component}:latest": ORIGINAL[component] for component in ("web", "code-sandbox")})
    if any(release.registry_digest(ref) != expected for ref, expected in unchanged.items()):
        raise ValueError("a Web or Lite Sandbox reference moved")
    if any(release.registry_digest(ref) not in (old, digest) for ref in targets):
        raise ValueError("a Server target moved outside the approved old/new digest pair")
    for registry in (GHCR, HUB):
        rollback = f"{registry}:2.0.7-pre-agent-bootstrap"
        existing = release.registry_digest(rollback, missing_ok=True)
        if existing is None:
            release.copy(f"docker://{registry}@{old}", rollback)
        if release.registry_digest(rollback) != old:
            raise ValueError("rollback tag does not preserve the original Server digest")
    for target in targets:
        if release.registry_digest(target) != digest:
            release.copy(f"docker://{candidate}", target)
        if release.registry_digest(target) != digest:
            raise ValueError(f"published manifest differs for {target}")
    for name, expected in hashes.items():
        if public.get(name) != expected:
            gh("release", "upload", TAG, "--repo", REPO, "--clobber", str(deployment / name))
    final = json.loads(gh("api", f"{ENDPOINT}/tags/{TAG}"))
    if final["id"] != state["id"] or {item["name"]: item["digest"] for item in final["assets"]} != {
        **hashes, "install.sh": ASSETS["install.sh"],
    }:
        raise ValueError("updated deployment checksums could not be confirmed")
    result = {"server": repair, "targets": targets, "assets": hashes, "unchanged": unchanged}
    (root / "publication.json").write_text(json.dumps(result, indent=2) + "\n")
    print(f"Published Server-only {TAG} repair: {digest}", flush=True)


if __name__ == "__main__":
    mode, *arguments = sys.argv[1:]
    if mode == "verify":
        arch, output = arguments
        verify(arch, Path(output))
    elif mode == "publish":
        publish(Path(arguments[0]))
    else:
        raise ValueError(f"unknown operation: {mode}")
