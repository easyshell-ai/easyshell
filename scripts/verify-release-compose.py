#!/usr/bin/env python3
"""Boot the exact OCI set on official Compose on a disposable native runner."""

import argparse
from contextlib import contextmanager
import hashlib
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

from upgrade_clock import LEGACY_SERVERS, corroborated


images = importlib.import_module("release-images")
ROOT = Path(__file__).resolve().parents[1]
# These disposable baselines use Asia/Shanghai in both the server image and JDBC.
# Require a reviewed storage clock for each new pin, independently of the runner.
UPGRADE_STORAGE_OFFSETS = {v: pin[1] for v, pin in LEGACY_SERVERS.items()}


def legacy_server(version):
    return f"{images.HUB}server:{version}@sha256:{LEGACY_SERVERS[version][0]}"


UPGRADE_BASES = {
    "2.0.3": ("1.2.42", "fd1e4006b046de8e2bcfecbcc33c22f97aec2cb1", {
        "server": legacy_server("2.0.3"),
        "web": images.HUB + "web:2.0.3@sha256:873192d4fa9ca677497c9496c5f52dd8512f29cb1d1341528725c545452a29b0",
        "code-sandbox": images.HUB + "code-sandbox:2.0.3@sha256:f795fe6ececea58befc0dc9e7eaaaf4e2ea31982802b89bbf096f35f2c88cf14",
    }),
    # v2.0.5 images were repaired from this commit, after the original tag.
    "2.0.5": ("1.2.56", "b9aad500c0978d71c3d958fcc7441ab2e033ad5d", {
        "server": legacy_server("2.0.5"),
        "web": images.HUB + "web:2.0.5@sha256:30b95a8a1a031491bc385ace316fff70c98a116348213ec4ff77ea7f4580faf8",
        "code-sandbox": images.HUB + "code-sandbox:2.0.5@sha256:15636e5ecc8d58e90937e0601379e0b47591ae514db892c690a2f9d882f6d4be",
    }),
    # Match the public deployment bundle after the 2.0.6 image repairs.
    "2.0.6": ("1.2.68", "fca35af1c28c1acfe36e129d864eb4a558e0006e", {
        "server": legacy_server("2.0.6"),
        "web": images.HUB + "web:2.0.6@sha256:27564614c4d9c69f8b155c597aafa35aa3d9d17b70406a3e9c7e2071cad977bf",
        "code-sandbox": images.HUB + "code-sandbox:2.0.6@sha256:1017e6e5675d802109dbf5708cec176f53674ad71874023a9ec24d42279120df",
    }),
    # The v2.0.7 bundle pins the repaired server from f3321276 alongside the tagged Compose sources.
    "2.0.7": ("1.2.69", "c8cd23e3ff09e63293ca39aa81e497b047de6143", {
        "server": legacy_server("2.0.7"),
        "web": images.HUB + "web:2.0.7@sha256:ac9ca6f6053e49f500483e8d58d1018e8513d08e67014500050a8aeac64eacb3",
        "code-sandbox": images.HUB + "code-sandbox:2.0.7@sha256:28bfce632fdaf3792b966fafb60d9213fd85ed50b750a020c8b69d8234adc5fb",
    }),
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
MIGRATIONS = (
    "easyshell-server/src/main/java/db/finalmigration",
    "easyshell-server/src/main/resources/db/finalmigration",
)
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


def isolated(config, directory, project, pinned, *, arch, candidate=True):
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
        platform = "linux/amd64" if component == "code-sandbox" else f"linux/{arch}"
        if service.get("platform", platform) != platform:
            raise ValueError(f"unexpected Compose platform for {name}")
        service["platform"] = platform
        if name == "easyshell-server" and candidate:
            # The bootstrap smoke uses the Web service's loopback origin.
            service["environment"]["PROVISION_SERVER_URL"] = "http://127.0.0.1"
        # Keep the bounded deep policy probes on native AMD64. The ARM64 job
        # still waits for the emulated Lite Sandbox's normal readiness check.
        if component == "code-sandbox" and candidate and arch == "amd64":
            service["environment"]["EASHELL_SANDBOX_DEEP_CHECKS"] = "1"
    return config


def prepare(directory, project, pinned, commit=None, *, arch, upgrade_from=None):
    (directory / "scripts").mkdir(parents=True)
    for name in sorted(BIND_FILES | {"docker-compose.yml"}):
        content = run("git", "-C", str(ROOT), "show", f"{commit}:{name}") if commit else (ROOT / name).read_bytes()
        (directory / name).write_bytes(content)
    env = {f"EASYSHELL_{component.upper().replace('-', '_')}_IMAGE": ref for component, ref in pinned.items()}
    if upgrade_from is not None:
        env["EASYSHELL_STORAGE_OFFSET"] = UPGRADE_STORAGE_OFFSETS[upgrade_from]
    config = json.loads(compose(directory, project, directory / "docker-compose.yml",
                                "config", "--format", "json", env=env))
    if commit is None:
        actual = config["services"]["easyshell-server"]["environment"].get("EASYSHELL_STORAGE_OFFSET")
        if actual != env.get("EASYSHELL_STORAGE_OFFSET"):
            raise ValueError("Compose did not preserve the requested storage clock")
    config_path = directory / "isolated.json"
    # Compose's rendered config already escapes container-time `$` for subsequent reads.
    config_path.write_text(json.dumps(isolated(config, directory, project, pinned, arch=arch,
                                               candidate=commit is None)))
    return config_path


def setup_status(dc, initialized):
    status = json.loads(dc("exec", "-T", "easyshell-web", "curl", "-fsS", "--max-time", "10",
                           "http://127.0.0.1/api/v1/setup/status"))
    if status.get("code") != 200 or status.get("data", {}).get("initialized") is not initialized:
        raise ValueError(f"unexpected setup state (expected initialized={initialized})")


def initialize(dc):
    setup_status(dc, False)
    token = dc("exec", "-T", "-u", "0", "easyshell-server", "cat", "/secrets/setup_token").decode().strip()
    password = secrets.token_urlsafe(24)
    request = json.dumps({"setupToken": token, "username": USER,
                          "password": password}).encode()
    response = json.loads(dc("exec", "-T", "easyshell-web", "curl", "-fsS", "--max-time", "10",
                             "-H", "Content-Type: application/json", "--data-binary", "@-",
                             "http://127.0.0.1/api/v1/setup/complete", data=request))
    if response.get("code") != 200:
        raise ValueError("could not initialize the disposable upgrade baseline")
    setup_status(dc, True)
    return password


def probe_agent_bootstrap(dc, password, expected_digests=None):
    def request(path, *, headers=(), body=None):
        # Send credentials on stdin and never include a response body in an error.
        options = [f"header = {json.dumps(header)}" for header in headers]
        if body is not None:
            options += ['header = "Content-Type: application/json"',
                        f"data-binary = {json.dumps(json.dumps(body))}"]
        try:
            return dc("exec", "-T", "easyshell-web", "curl", "-q", "-fsS", "--max-time", "30",
                      "--config", "-", f"http://127.0.0.1/api/v1/{path}",
                      data=("\n".join(options) + "\n").encode())
        except subprocess.CalledProcessError:
            raise ValueError(f"Agent bootstrap probe failed at {path}") from None

    def data(path, **kwargs):
        response = json.loads(request(path, **kwargs))
        if response.get("code") != 200 or not isinstance(response.get("data"), dict):
            raise ValueError(f"Agent bootstrap probe returned an invalid response at {path}")
        return response["data"]

    login = data("auth/login", body={"username": USER, "password": password})
    session = data("host/install-sessions", body={"mode": "bound", "hostname": "release-ci-agent"},
                   headers=(f"Authorization: Bearer {login['accessToken']}",))
    command = session.get("command") or ""
    token = re.search(r"'X-EasyShell-Bootstrap: ([A-Za-z0-9_-]{43})'", command)
    if token is None or not session.get("agentId"):
        raise ValueError("could not create a disposable bound Agent install session")
    headers = (f"X-EasyShell-Bootstrap: {token[1]}",)
    for arch in ("amd64", "arm64"):
        config = data(f"agent/bootstrap/config?arch={arch}", headers=headers)
        binary = request(f"agent/bootstrap/artifact?arch={arch}", headers=headers)
        digest = hashlib.sha256(binary).hexdigest()
        if (config.get("agentId") != session["agentId"] or not config.get("enrollmentToken")
                or config.get("artifactSha256") != digest
                or (expected_digests is not None and expected_digests[arch] != digest)):
            raise ValueError(f"Agent bootstrap config and artifact differ for {arch}")
    print("PASS bound Agent bootstrap config and both bundled artifact digests", flush=True)


def sql(dc, statement):
    # Read the generated rehearsal password inside MySQL; never pass it as an argument.
    return dc("exec", "-T", "easyshell-mysql", "sh", "-ec",
              'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysql -uroot -NB easyshell',
              data=statement.encode()).decode().strip()


def history(dc):
    return sql(dc, "SELECT installed_rank, version, checksum, success FROM flyway_schema_history "
               "ORDER BY installed_rank;").splitlines()


def check_storage_clock(dc, base_version=None):
    expected = "+00:00" if base_version is None else UPGRADE_STORAGE_OFFSETS[base_version]
    if sql(dc, "SELECT storage_offset FROM storage_clock WHERE id=1;") != expected:
        raise ValueError(f"unexpected storage clock after startup (expected {expected})")


def seed_legacy_schedules(dc):
    # Keep both definitions paused: an upgrade must not dispatch work to a fixture host.
    sql(dc, f"""
        INSERT INTO ai_scheduled_task
            (name, task_type, enabled, created_by, execution_user_id, definition_version,
             cron_expression, time_zone, target_type, target_ids, security_policy_json)
        SELECT 'release-script', 'inspect', FALSE, id, id, 3, '0 30 1 * * *', 'CET', 'agent', 'fixture', NULL
        FROM sys_user WHERE username='{USER}'
        UNION ALL
        SELECT 'release-scan', 'SECURITY_SCAN', FALSE, id, id, 7, '0 0 9 * * *', '+05:45', 'agent', 'fixture',
               JSON_OBJECT('objective', 'review')
        FROM sys_user WHERE username='{USER}';
    """)


def check_upgraded_schedules(dc, base_version=None):
    rows = sql(dc, """
        SELECT task_type, definition_version, time_zone, overlap_policy,
               (SELECT COUNT(*) FROM ai_schedule_occurrence WHERE scheduled_task_id=ai_scheduled_task.id)
        FROM ai_scheduled_task
        WHERE name IN ('release-script', 'release-scan') AND enabled=FALSE AND script_due_epoch IS NULL
          AND ai_provider IS NULL AND ai_model IS NULL AND reasoning_effort IS NULL
        ORDER BY name;
    """).splitlines()
    retained = 1 if base_version == "2.0.7" else 0
    if rows != [f"SECURITY_SCAN\t7\t+05:45\tBOTH\t{retained}", "inspect\t3\tCET\tBOTH\t0"]:
        raise ValueError("legacy schedules changed or ran during upgrade")


def seed_207_history(dc):
    # Exercise a real DATETIME and a TIMESTAMP at the same instant without scheduling work.
    sql(dc, f"""
        SET time_zone = '+08:00';
        SET @owner = (SELECT id FROM sys_user WHERE username='{USER}');
        SET @at = '2026-11-01 13:30:00.123456';
        INSERT INTO agent (id, hostname, ip, status, registered_at, registered_epoch_ms)
        VALUES ('release-clock', 'release-clock', '127.0.0.1', 0, @at, FLOOR(UNIX_TIMESTAMP(@at) * 1000));
        INSERT INTO script (name, content, script_type, version, is_public, is_template, created_by, created_at)
        VALUES ('release-library', 'printf retained', 'shell', 4, FALSE, FALSE, @owner, @at);
        INSERT INTO ai_inspect_report (scheduled_task_id, task_name, task_type, created_by, status,
                                       script_output, ai_analysis, created_at)
        SELECT id, name, task_type, @owner, 'success', 'retained', 'reviewed', @at
        FROM ai_scheduled_task WHERE name='release-script';
        INSERT INTO monitor_probe (name, kind, enabled, target, interval_seconds, timeout_seconds,
                                   last_status, last_run_at, created_by, created_at)
        VALUES ('release-probe', 'HTTP', FALSE, 'https://example.invalid', 60, 5, 'HEALTHY', @at, @owner, @at);
        SET @probe = LAST_INSERT_ID();
        INSERT INTO monitor_probe_run (probe_id, status, started_at, finished_at, created_at)
        VALUES (@probe, 'HEALTHY', @at, @at, @at);
        INSERT INTO monitor_metric_point (probe_id, run_id, metric_key, value_double, recorded_at)
        VALUES (@probe, LAST_INSERT_ID(), 'http_status', 200, @at);
        SET @scan_plan = (SELECT id FROM ai_scheduled_task WHERE name='release-scan');
        INSERT INTO host_security_scan (scan_type, actor_user_id, ai_session_id, submission_key_digest,
            request_digest, status, request_snapshot_json, scheduled_task_id, occurrence_id, created_at, finished_at)
        VALUES ('SCHEDULED', @owner, 'release-session', SHA2('submission',256), SHA2('request',256),
            'COMPLETED', '{{}}', @scan_plan, 'release-occurrence', @at, @at);
        INSERT INTO ai_schedule_occurrence (id, scheduled_task_id, slot_key, state, definition_version,
            scheduled_for, definition_snapshot_json, target_snapshot_json, scan_id, run_id, created_at)
        VALUES ('release-occurrence', @scan_plan, 'security:release', 'COMPLETED', 7, @at,
            '{{"objective":"review"}}', '["fixture"]', LAST_INSERT_ID(), 'release-run', @at);
        INSERT INTO task (id, name, status, timeout_seconds, script_id, created_by, approval_status,
                          source, created_at, finished_at)
        SELECT 'release-task', 'release-task', 5, 60, MIN(id), @owner, 'rejected', 'manual', @at, @at
        FROM script WHERE is_template=TRUE;
        INSERT INTO dispatch_confirmation (id, pending_task_id, submitted_by, submitted_username, source,
            script_type, final_script, targets_json, script_preview, timeout_seconds, intent_hmac, risk_level,
            status, created_at, expires_at, decided_at, decided_by)
        VALUES ('release-decision', 'release-task', @owner, '{USER}', 'manual', 'shell',
            'printf historical', '["fixture"]', 'printf historical', 60, SHA2('opaque historical evidence',256),
            'HIGH', 'rejected', @at, DATE_ADD(@at, INTERVAL 15 MINUTE), @at, @owner);
    """)


def read_207_history(dc):
    if not corroborated(lambda query: sql(dc, query), UPGRADE_STORAGE_OFFSETS["2.0.7"]):
        raise ValueError("Missing historical Agent clock evidence")
    data = sql(dc, f"""
        SET time_zone = '+08:00';
        SELECT u.id, s.id, s.version, SHA2(s.content,256), r.id, r.status, r.script_output, r.ai_analysis,
               t.id, p.id, m.id, m.status, v.id, v.metric_key, v.value_double,
               a.script_id, SHA2(b.content,256), d.intent_hmac, d.expires_at,
               o.id, o.scan_id, o.run_id, o.definition_snapshot_json, o.target_snapshot_json, UNIX_TIMESTAMP(r.created_at)
        FROM sys_user u JOIN script s ON s.created_by=u.id
            JOIN ai_inspect_report r ON r.created_by=u.id JOIN ai_scheduled_task t ON t.id=r.scheduled_task_id
            JOIN monitor_probe p ON p.created_by=u.id JOIN monitor_probe_run m ON m.probe_id=p.id
            JOIN monitor_metric_point v ON v.probe_id=p.id AND v.run_id=m.id
            JOIN task a ON a.created_by=u.id AND a.id='release-task' AND a.status=5 AND a.approval_status='rejected'
            JOIN script b ON b.id=a.script_id AND b.is_template
            JOIN dispatch_confirmation d ON d.pending_task_id=a.id AND d.status='rejected'
            JOIN host_security_scan h ON h.actor_user_id=u.id AND h.status='COMPLETED'
            JOIN ai_schedule_occurrence o ON o.id=h.occurrence_id AND o.scan_id=h.id
                AND o.scheduled_task_id=h.scheduled_task_id AND o.state='COMPLETED' AND o.definition_version=7
        WHERE u.username='{USER}' AND s.name='release-library' AND NOT s.is_template AND NOT s.is_public
            AND t.name='release-script' AND p.name='release-probe' AND NOT p.enabled
            AND s.created_at=r.created_at AND r.created_at=m.started_at AND m.started_at=v.recorded_at
            AND d.dispatched_task_id IS NULL AND d.consumed_at IS NULL AND d.decided_at=r.created_at
            AND o.scheduled_for=r.created_at AND h.finished_at=r.created_at
            AND p.last_run_at=m.started_at AND r.created_at='2026-11-01 13:30:00.123456';
    """)
    if len(data.splitlines()) != 1:
        raise ValueError("missing or duplicated 2.0.7 history, or inconsistent historical timestamps")
    return data


def version_key(version):
    return tuple(map(int, version.split(".")))


def migration_versions():
    versions = []
    for directory in MIGRATIONS:
        for path in (ROOT / directory).glob("V*__*"):
            if match := re.fullmatch(r"V(\d+(?:[._]\d+)+)__.+\.(?:java|sql)", path.name):
                versions.append(match.group(1).replace("_", "."))
    if not versions or len(set(versions)) != len(versions):
        raise ValueError("expected a nonempty final migration chain with unique versions")
    return sorted(versions, key=version_key)


def check_history(rows, expected):
    if not rows or any(row.split("\t")[-1] != "1" for row in rows) or rows[-1].split("\t")[1] != expected:
        raise ValueError(f"Flyway did not finish at {expected} with a successful history")


def check_fresh_history(rows, versions):
    check_history(rows, versions[-1])
    applied = [row.split("\t")[1] for row in rows]
    if applied != versions:
        raise ValueError(f"unexpected Flyway fresh migrations: expected {versions}, applied {applied}")


def check_upgrade_history(before, after, versions):
    check_history(after, versions[-1])
    if after[:len(before)] != before:
        raise ValueError("the released Flyway history changed during upgrade")
    baseline = version_key(before[-1].split("\t")[1])
    expected = [version for version in versions if version_key(version) > baseline]
    applied = [row.split("\t")[1] for row in after[len(before):]]
    if applied != expected:
        raise ValueError(f"unexpected Flyway upgrade migrations: expected {expected}, applied {applied}")


def start(dc):
    dc("up", "-d", "--no-build", "--wait", "--wait-timeout", "480")
    page = dc("exec", "-T", "easyshell-web", "curl", "-fsS", "--max-time", "10", "http://127.0.0.1/")
    if b"<html" not in page.lower():
        raise ValueError("web did not return the application page")


def exercise(project, candidate, release=None, *, base_version=None, base_schema=None, agent_digests=None):
    def commands(path):
        return lambda *args, **kwargs: compose(path.parent, project, path, *args, **kwargs)

    active = commands(release or candidate)
    try:
        start(active)
        versions = migration_versions()
        if release is None:
            check_fresh_history(history(active), versions)
            check_storage_clock(active)
            setup_status(active, False)
            active("exec", "-T", "-u", "10001:10001", "easyshell-server",
                   "ping", "-c", "1", "-W", "2", "127.0.0.1")
            probe_agent_bootstrap(active, initialize(active), agent_digests)
            print("PASS official Compose fresh startup", flush=True)
            return

        before = history(active)
        check_history(before, base_schema)
        initialize(active)
        user_query = f"SELECT id, username FROM sys_user WHERE username='{USER}';"
        user = sql(active, user_query)
        if not user:
            raise ValueError(f"setup account missing from {base_version} database")
        seed_legacy_schedules(active)
        if base_version == "2.0.7":
            seed_207_history(active)
            evidence = read_207_history(active)
        active("down", "--remove-orphans")  # Keep project volumes for the upgrade.
        active = commands(candidate)
        start(active)
        check_upgrade_history(before, history(active), versions)
        check_storage_clock(active, base_version)
        check_upgraded_schedules(active, base_version)
        if base_version == "2.0.7":
            if read_207_history(active) != evidence:
                raise ValueError("2.0.7 script, report or monitor history changed")
            applied = history(active)
            active("restart", "easyshell-server")
            active("up", "-d", "--no-build", "--wait", "--wait-timeout", "480")
            check_storage_clock(active, base_version)
            check_upgraded_schedules(active, base_version)
            if history(active) != applied or read_207_history(active) != evidence:
                raise ValueError("2.0.7 upgrade is not stable across restart")
        if sql(active, user_query) != user:
            raise ValueError(f"{base_version} setup account did not survive the upgrade")
        setup_status(active, True)
        print(f"PASS official Compose {base_version} upgrade", flush=True)
    except Exception:
        # Status is useful and does not print container logs or environment/credentials.
        print(active("ps", "--all").decode(), flush=True)
        raise
    finally:
        active("down", "--volumes", "--remove-orphans")
        if release is not None:
            # Also remove volumes that might exist only in the older Compose definition.
            commands(release)("down", "--volumes", "--remove-orphans")


def require_native_runner(arch):
    if (os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted"
            or os.environ.get("RUNNER_ARCH") != images.COMPOSE_RUNNER_ARCHES[arch]):
        raise ValueError(f"requires a disposable GitHub-hosted native {arch} runner")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("images", type=Path)
    parser.add_argument("proof", type=Path)
    parser.add_argument("--arch", choices=images.COMPOSE_RUNNER_ARCHES, required=True)
    args = parser.parse_args()
    arch = args.arch
    try:
        require_native_runner(arch)
    except ValueError as error:
        parser.error(str(error))
    version = os.environ["RELEASE_VERSION"]
    proof, records = images.load_images(args.images, version)
    for base_version, (_, commit, _) in UPGRADE_BASES.items():
        run("git", "-C", str(ROOT), "fetch", "--no-tags", "--depth=1", "origin", commit)
        # Source and image baselines are independent pins, not mutable tag lookups.
        if run("git", "-C", str(ROOT), "rev-parse", "FETCH_HEAD").decode().strip() != commit:
            raise ValueError(f"wrong {base_version} source received")

    nonce = secrets.token_hex(8)
    with tempfile.TemporaryDirectory(prefix="es-release-", dir=os.environ["RUNNER_TEMP"]) as temp, \
            registry(f"es-release-registry-{nonce}") as address:
        directory = Path(temp)
        candidate = {
            name: images.stage(archive, f"{address}/easyshell-{name}:candidate", proof["images"][name]["digest"])
            for name, (archive, _) in records.items()
        }
        fresh_project = f"es-release-fresh-{nonce}"
        exercise(fresh_project, prepare(directory / "fresh", fresh_project, candidate, arch=arch))
        for base_version, (schema, commit, pinned) in UPGRADE_BASES.items():
            stage = directory / base_version
            upgrade_project = f"es-release-upgrade-{base_version.replace('.', '-')}-{nonce}"
            exercise(upgrade_project, prepare(stage / "target", upgrade_project, candidate, arch=arch,
                                             upgrade_from=base_version),
                     prepare(stage / "released", upgrade_project, pinned, commit, arch=arch),
                     base_version=base_version, base_schema=schema)
    receipt = {"platform": f"linux/{arch}", "releaseSet": proof}
    args.proof.write_text(json.dumps(receipt, indent=2) + "\n")


if __name__ == "__main__":
    main()
