#!/usr/bin/env python3
"""Boot the exact OCI set on the official Compose stack on a disposable amd64 runner."""

import argparse
from contextlib import contextmanager
import importlib
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import time
from urllib.error import URLError
from urllib.request import build_opener, ProxyHandler


images = importlib.import_module("release-images")
ROOT = Path(__file__).resolve().parents[1]
BASE_COMMIT = "fd1e4006b046de8e2bcfecbcc33c22f97aec2cb1"  # v2.0.3
BASE_IMAGES = {
    "server": images.HUB + "server:2.0.3@sha256:53ac7b0c5396444efdde155947abf47f40f78dbeb618da2d43ccbbe50ab8a14d",
    "web": images.HUB + "web:2.0.3@sha256:873192d4fa9ca677497c9496c5f52dd8512f29cb1d1341528725c545452a29b0",
    "code-sandbox": images.HUB + "code-sandbox:2.0.3@sha256:f795fe6ececea58befc0dc9e7eaaaf4e2ea31982802b89bbf096f35f2c88cf14",
}
REGISTRY = "docker.io/library/registry:2.8.3@sha256:a3d8aaa63ed8681a604f1dea0aa03f100d5895b6a58ace528858a7b332415373"
SERVICES = {
    "easyshell-secrets": "server",
    "easyshell-server": "server",
    "easyshell-web": "web",
    "easyshell-code-sandbox": "code-sandbox",
    "easyshell-mysql": "mysql",
    "easyshell-db-user": "mysql",
    "easyshell-redis": "redis",
}
BIND_FILES = {"scripts/mysql84-entrypoint.sh", "scripts/upgrade-db-app-user.sh"}
MIGRATIONS = "easyshell-server/src/main/java/db/finalmigration"
USER = "release-ci-upgrade"


def run(*args, data=None, env=None):
    return subprocess.run(args, input=data, stdout=subprocess.PIPE, check=True, env=env).stdout


@contextmanager
def registry(name):
    # Ephemeral, loopback-only transport from OCI archives to the Docker engine.
    run("docker", "run", "--rm", "-d", "--name", name, "--label", f"io.easyshell.release-gate={name}",
        "-p", "127.0.0.1::5000", REGISTRY)
    try:
        address = run("docker", "port", name, "5000/tcp").decode().strip()
        if not re.fullmatch(r"127\.0\.0\.1:[0-9]+", address):
            raise ValueError(f"unexpected registry address: {address}")
        http = build_opener(ProxyHandler({}))
        for _ in range(30):
            try:
                with http.open(f"http://{address}/v2/", timeout=2):
                    break
            except (OSError, URLError):
                time.sleep(1)
        else:
            raise ValueError("ephemeral registry did not become ready")
        yield address
    finally:
        run("docker", "rm", "-f", "-v", name)


def compose(directory, project, config, *args, data=None, env=None):
    # Ignore inherited Compose settings, host app settings, and registry credentials.
    process_env = {key: os.environ[key] for key in ("PATH", "HOME")}
    process_env["DOCKER_HOST"] = "unix:///var/run/docker.sock"
    process_env["DOCKER_CONFIG"] = str(directory.parent / "docker-config")
    process_env.update(env or {})
    return run("docker", "compose", "--project-directory", str(directory), "-p", project,
               "--env-file", "/dev/null", "-f", str(config), *args, data=data, env=process_env)


def isolated(config, directory, project, pinned):
    if config["name"] != project or set(config["services"]) != set(SERVICES):
        raise ValueError("unexpected Compose project or services")
    for kind in ("networks", "volumes"):
        for key, definition in config[kind].items():
            allowed = {"name", "internal", "ipam"} if kind == "networks" else {"name"}
            if (set(definition) - allowed or definition["name"] != f"{project}_{key}"
                    or definition.get("ipam")):
                raise ValueError(f"non-project-local Compose {kind}: {key}")
    for name, service in config["services"].items():
        if any(key in service for key in ("build", "network_mode", "env_file", "volumes_from", "devices")):
            raise ValueError(f"unexpected build or host dependency for {name}")
        if service.get("privileged"):
            raise ValueError(f"privileged service: {name}")
        image = service["image"]
        component = SERVICES[name]
        if not re.search(rf"@{images.DIGEST}$", image) or (component in pinned and image != pinned[component]):
            raise ValueError(f"unverified image for {name}: {image}")
        if component not in pinned and not image.startswith(component + ":"):
            raise ValueError(f"unexpected infrastructure image for {name}: {image}")
        for mount in service.get("volumes", []):
            if mount["type"] == "volume" and mount.get("source") in config["volumes"]:
                continue
            if (mount["type"] != "bind" or not mount.get("read_only")
                    or Path(mount["source"]) not in {directory / path for path in BIND_FILES}):
                raise ValueError(f"unexpected host mount for {name}")
        service.pop("container_name", None)
        service.pop("ports", None)
        # Deep probes run on the exact candidate Sandbox image, under official limits.
        if name == "easyshell-code-sandbox" and pinned != BASE_IMAGES:
            service["environment"]["EASHELL_SANDBOX_DEEP_CHECKS"] = "1"
    return config


def prepare(directory, project, pinned, commit=None):
    (directory / "scripts").mkdir(parents=True)
    for name in sorted(BIND_FILES | {"docker-compose.yml"}):
        content = run("git", "-C", str(ROOT), "show", f"{commit}:{name}") if commit else (ROOT / name).read_bytes()
        (directory / name).write_bytes(content)
    env = {f"EASYSHELL_{component.upper().replace('-', '_')}_IMAGE": ref for component, ref in pinned.items()}
    config = json.loads(compose(directory, project, directory / "docker-compose.yml",
                                "config", "--format", "json", env=env))
    config_path = directory / "isolated.json"
    # Compose's rendered config already escapes container-time `$` for subsequent reads.
    config_path.write_text(json.dumps(isolated(config, directory, project, pinned)))
    return config_path


def setup_status(dc, initialized):
    status = json.loads(dc("exec", "-T", "easyshell-web", "curl", "-fsS", "--max-time", "10",
                           "http://127.0.0.1/api/v1/setup/status"))
    if status.get("code") != 200 or status.get("data", {}).get("initialized") is not initialized:
        raise ValueError(f"unexpected setup state (expected initialized={initialized})")


def initialize(dc):
    setup_status(dc, False)
    token = dc("exec", "-T", "-u", "0", "easyshell-server", "cat", "/secrets/setup_token").decode().strip()
    request = json.dumps({"setupToken": token, "username": USER,
                          "password": secrets.token_urlsafe(24)}).encode()
    response = json.loads(dc("exec", "-T", "easyshell-web", "curl", "-fsS", "--max-time", "10",
                             "-H", "Content-Type: application/json", "--data-binary", "@-",
                             "http://127.0.0.1/api/v1/setup/complete", data=request))
    if response.get("code") != 200:
        raise ValueError("could not initialize the disposable 2.0.3 deployment")
    setup_status(dc, True)


def sql(dc, statement):
    # Read the generated rehearsal password inside MySQL; never pass it as an argument.
    return dc("exec", "-T", "easyshell-mysql", "sh", "-ec",
              'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysql -uroot -NB easyshell',
              data=statement.encode()).decode().strip()


def history(dc):
    return sql(dc, "SELECT installed_rank, version, checksum, success FROM flyway_schema_history "
               "ORDER BY installed_rank;").splitlines()


def migration_version():
    versions = [tuple(map(int, parts.groups())) for path in (ROOT / MIGRATIONS).glob("V*__*.java")
                if (parts := re.fullmatch(r"V(\d+)_(\d+)_(\d+)__.+\.java", path.name))]
    return ".".join(map(str, max(versions)))


def check_history(rows, expected):
    if not rows or any(row.split("\t")[-1] != "1" for row in rows) or rows[-1].split("\t")[1] != expected:
        raise ValueError(f"Flyway did not finish at {expected} with a successful history")


def start(dc):
    dc("up", "-d", "--no-build", "--wait", "--wait-timeout", "480")
    page = dc("exec", "-T", "easyshell-web", "curl", "-fsS", "--max-time", "10", "http://127.0.0.1/")
    if b"<html" not in page.lower():
        raise ValueError("web did not return the application page")


def exercise(project, candidate, release=None):
    def commands(path):
        return lambda *args, **kwargs: compose(path.parent, project, path, *args, **kwargs)

    active = commands(release or candidate)
    try:
        start(active)
        if release is None:
            check_history(history(active), migration_version())
            setup_status(active, False)
            active("exec", "-T", "-u", "10001:10001", "easyshell-server",
                   "ping", "-c", "1", "-W", "2", "127.0.0.1")
            print("PASS official Compose fresh startup", flush=True)
            return

        before = history(active)
        check_history(before, "1.2.42")
        initialize(active)
        user_query = f"SELECT id, username FROM sys_user WHERE username='{USER}';"
        user = sql(active, user_query)
        if not user:
            raise ValueError("setup account missing from 2.0.3 database")
        active("down", "--remove-orphans")  # Keep project volumes for the upgrade.
        active = commands(candidate)
        start(active)
        after = history(active)
        check_history(after, migration_version())
        if after[:len(before)] != before or sql(active, user_query) != user:
            raise ValueError("2.0.3 history or setup account did not survive the upgrade")
        if len(after) != len(before) + 1:
            raise ValueError("2.0.3 must upgrade with exactly one release migration")
        setup_status(active, True)
        print("PASS official Compose 2.0.3 upgrade", flush=True)
    except Exception:
        # Status is useful and does not print container logs or environment/credentials.
        print(active("ps", "--all").decode(), flush=True)
        raise
    finally:
        active("down", "--volumes", "--remove-orphans")
        if release is not None:
            # Also remove volumes that might exist only in the older Compose definition.
            commands(release)("down", "--volumes", "--remove-orphans")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("images", type=Path)
    parser.add_argument("proof", type=Path)
    args = parser.parse_args()
    if (os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted"
            or os.environ.get("RUNNER_ARCH") != "X64"):
        parser.error("requires a disposable GitHub-hosted amd64 runner")
    version = os.environ["RELEASE_VERSION"]
    proof, records = images.load_images(args.images, version)
    run("git", "-C", str(ROOT), "fetch", "--no-tags", "--depth=1", "origin", BASE_COMMIT)
    # Source and image baselines are independent pins, not mutable tag lookups.
    if run("git", "-C", str(ROOT), "rev-parse", "FETCH_HEAD").decode().strip() != BASE_COMMIT:
        raise ValueError("wrong 2.0.3 source received")

    nonce = secrets.token_hex(8)
    with tempfile.TemporaryDirectory(prefix="es-release-", dir=os.environ["RUNNER_TEMP"]) as temp, \
            registry(f"es-release-registry-{nonce}") as address:
        directory = Path(temp)
        candidate = {
            name: images.stage(archive, f"{address}/easyshell-{name}:candidate", proof["images"][name]["digest"])
            for name, (archive, _) in records.items()
        }
        fresh_project = f"es-release-fresh-{nonce}"
        upgrade_project = f"es-release-upgrade-{nonce}"
        exercise(fresh_project, prepare(directory / "fresh", fresh_project, candidate))
        exercise(upgrade_project, prepare(directory / "target", upgrade_project, candidate),
                 prepare(directory / "released", upgrade_project, BASE_IMAGES, BASE_COMMIT))
    args.proof.write_text(json.dumps(proof, indent=2) + "\n")


if __name__ == "__main__":
    main()
