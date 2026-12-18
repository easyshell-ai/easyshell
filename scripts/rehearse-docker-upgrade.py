#!/usr/bin/env python3
"""Disposable, no-port Compose rehearsal. Does not read repository .env or run builds.

prepare: pure 1.1.2 schema fixture -> full dump -> separate-instance restore comparison.
candidate: supplied local immutable image -> direct migration -> repeat startup comparison.
cleanup: delete only this run's labelled resources; private evidence files are retained.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import tarfile
import tempfile
import time
import io
import importlib.util
import sys


def credential_helper():
    spec = importlib.util.spec_from_file_location("credential_fixture", Path(__file__).with_name("rehearsal-credentials.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module

ROOT = Path(__file__).resolve().parent.parent
SCHEMA = ROOT / "easyshell-server/src/test/resources/db/released-1.1.2.sql"
SEED = ROOT / "scripts/fixtures/docker-upgrade-112-seed.sql"
COMMIT = "db20540b3e28066910b9c886779522003f6f95c0"
LABEL = "io.easyshell.upgrade-rehearsal"


def run(args, data=None):
    result = subprocess.run(args, input=data, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if result.returncode:
        # Docker stderr or application logs might contain credentials: keep private, never echo.
        raise RuntimeError(f"command failed: {args[0]} (exit {result.returncode}); inspect private evidence")
    return result.stdout


def image_id(reference):
    return json.loads(run(["docker", "image", "inspect", reference]))[0]["Id"]


def dc(state, *args, data=None):
    return run(["docker", "compose", "--env-file", str(state / "empty.env"),
                "--project-directory", str(state), "-p", state.name, "-f", str(state / "compose.json"),
                *args], data)


def private_write(path, data):
    path.write_bytes(data if isinstance(data, bytes) else data.encode())
    path.chmod(0o600)


def load(state):
    if not re.fullmatch(r"es112-proof-[a-f0-9]{12}", state.name):
        raise ValueError("only generated es112-proof-* state directories accepted")
    config = json.loads((state / "compose.json").read_text())
    if config["name"] != state.name:
        raise ValueError("state project mismatch")
    for definition in config.get("volumes", {}).values():
        if definition.get("external") or definition.get("name") or definition.get("driver_opts"):
            raise ValueError("only project-local new volumes allowed")
        if definition.get("labels", {}).get(LABEL) != state.name:
            raise ValueError("volume definition ownership mismatch")
    for definition in config.get("networks", {}).values():
        if definition.get("external") or definition.get("name") or not definition.get("internal"):
            raise ValueError("only private project-local networks allowed")
    for service in config["services"].values():
        if service.get("ports") or service.get("container_name") or service.get("build"):
            raise ValueError("unexpected public ports/container name/build")
        for mount in service.get("volumes", []):
            if isinstance(mount, str) and mount.startswith("/"):
                raise ValueError("host mounts forbidden")
            if not isinstance(mount, str) or mount.split(":")[0] not in config["volumes"]:
                raise ValueError("unrecognised volume source")
    return config


def assert_owned(state):
    # Check live IDs, not global container names; every mutating later phase calls this.
    for container in dc(state, "ps", "--all", "-q").decode().split():
        obj = json.loads(run(["docker", "inspect", container]))[0]
        labels = obj["Config"]["Labels"]
        if labels.get("com.docker.compose.project") != state.name or labels.get(LABEL) != state.name:
            raise ValueError("container ownership mismatch")
        if obj["HostConfig"].get("PortBindings"):
            raise ValueError("unexpected published port")
    for name in load(state)["volumes"]:
        target = state.name + "_" + name
        result = subprocess.run(["docker", "volume", "inspect", target], capture_output=True)
        if result.returncode:
            continue
        labels = json.loads(result.stdout)[0].get("Labels") or {}
        if labels.get("com.docker.compose.project") != state.name or labels.get(LABEL) != state.name:
            raise ValueError("volume ownership mismatch")


def cid(state, service):
    value = dc(state, "ps", "--all", "-q", service).decode().strip()
    if not value or "\n" in value:
        raise ValueError("missing or non-single rehearsal container")
    return value


def sql(state, service, text):
    # Password read only in the private rehearsal volume, never in argv/env on host.
    return run(["docker", "exec", "-i", cid(state, service), "sh", "-ec",
                'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysql -uroot --batch --raw --skip-column-names easyshell'], text.encode())


def wait_db(state, service):
    for _ in range(90):
        try:
            # No database selected: initialization may still be creating it.
            run(["docker", "exec", cid(state, service), "sh", "-ec",
                 'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysql -uroot -Nse "SELECT 1"'])
            return
        except RuntimeError:
            time.sleep(2)
    raise RuntimeError("rehearsal MySQL readiness timeout")


def snapshot(state, service, columns, final_schema=False):
    result = {}
    for table, names in sorted(columns.items()):
        if final_schema and table == "agent_definitions":
            # Final contract intentionally removes this budget field; never claim it retained.
            names = [name for name in names if name != "max_iterations"]
        # Compare all original field values as sorted row SHA256, independent of added columns.
        fields = ",".join("IFNULL(HEX(`" + name + "`),'NULL')" for name in names)
        query = f"SELECT SHA2(CONCAT_WS('|',{fields}),256) FROM `{table}` ORDER BY 1;"
        result[table] = sql(state, service, query).decode().splitlines()
    return result


def columns_for(state):
    rows = sql(state, "easyshell-mysql", "SELECT TABLE_NAME,COLUMN_NAME FROM information_schema.columns WHERE table_schema=DATABASE() ORDER BY TABLE_NAME,ORDINAL_POSITION;")
    result = {}
    for line in rows.decode().splitlines():
        table, column = line.split("\t")
        result.setdefault(table, []).append(column)
    if len(result) != 22 or "flyway_schema_history" in result:
        raise ValueError("fixture is not pure released 22-table schema")
    return result


def prepare(base, credential_libraries=None):
    state = base / ("es112-proof-" + secrets.token_hex(6))
    state.mkdir(mode=0o700, parents=False)
    private_write(state / "empty.env", "")
    mysql_image = image_id("mysql:8.0.28")
    redis_image = image_id("redis:7-alpine")
    secret_values = {key: secrets.token_hex(16) for key in (
        "db_password", "jwt_secret", "encryption_key", "agent_register_secret", "setup_token")}
    import base64
    secret_values["dispatch_hmac_key"] = base64.b64encode(secrets.token_bytes(32)).decode()
    secret_values["code-sandbox-key"] = secrets.token_hex(16)
    labels = {LABEL: state.name}
    db = {"image": mysql_image, "pull_policy": "never", "labels": labels,
          "environment": {"MYSQL_ROOT_PASSWORD_FILE": "/secrets/db_password", "MYSQL_DATABASE": "easyshell"},
          "volumes": ["secrets:/secrets:ro", "mysql_data:/var/lib/mysql"],
          "command": ["--character-set-server=utf8mb4", "--collation-server=utf8mb4_unicode_ci"],
          "mem_limit": "768m", "cpus": 1, "networks": ["proof"]}
    restore = dict(db, volumes=["secrets:/secrets:ro", "restore_data:/var/lib/mysql"])
    config = {"name": state.name, "services": {
        "secret-loader": {"image": mysql_image, "pull_policy": "never", "labels": labels,
                          "entrypoint": ["sh", "-ec", "umask 077; tar -C /secrets -xf -; chmod 700 /secrets"],
                          "volumes": ["secrets:/secrets"], "network_mode": "none", "stdin_open": True},
        "easyshell-mysql": db, "restore-mysql": restore,
        "easyshell-redis": {"image": redis_image, "pull_policy": "never", "labels": labels,
                            "volumes": ["redis_data:/data"], "networks": ["proof"], "mem_limit": "128m"}},
        "volumes": {key: {"labels": labels} for key in ("secrets", "mysql_data", "restore_data", "redis_data", "sandbox_state")},
        "networks": {"proof": {"internal": True, "labels": labels}}}
    private_write(state / "compose.json", json.dumps(config, indent=2))
    # Refuse even improbable project collision before creating anything in Docker.
    if run(["docker", "ps", "-aq", "--filter", "label=com.docker.compose.project=" + state.name]).strip():
        raise ValueError("project collision")
    for key in config["volumes"]:
        check = subprocess.run(["docker", "volume", "inspect", state.name + "_" + key], capture_output=True)
        if check.returncode == 0:
            raise ValueError("volume collision")
    # Export fixture source/hashes without any application secrets.
    private_write(state / "released-schema.sql", SCHEMA.read_bytes())
    private_write(state / "seed.sql", SEED.read_bytes())
    private_write(state / "provenance.json", json.dumps({
        "baseline_commit": COMMIT, "source": "entity-derived schema fixture; NOT original image execution",
        "schema_sha256": hashlib.sha256(SCHEMA.read_bytes()).hexdigest(),
        "seed_sha256": hashlib.sha256(SEED.read_bytes()).hexdigest(),
        "mysql_image": mysql_image, "redis_image": redis_image}, indent=2))
    env_mapping = {"MYSQL_PASSWORD": "db_password", "JWT_SECRET": "jwt_secret", "ENCRYPTION_KEY": "encryption_key",
                   "AGENT_REGISTER_SECRET": "agent_register_secret", "EASYSHELL_SETUP_TOKEN": "setup_token",
                   "EASYSHELL_DISPATCH_HMAC_KEY": "dispatch_hmac_key"}
    secret_values["server.env"] = "".join(f"{env}={secret_values[key]}\n" for env, key in env_mapping.items())
    archive = io.BytesIO()
    with tarfile.open(fileobj=archive, mode="w") as tar:
        for key, value in secret_values.items():
            info = tarfile.TarInfo(key)
            payload = value.encode()
            info.size = len(payload)
            info.mode = 0o400 if key == "code-sandbox-key" else 0o600
            info.uid = info.gid = 65532 if key == "code-sandbox-key" else 0
            tar.addfile(info, io.BytesIO(payload))
    private_write(state / "secrets.tar", archive.getvalue())
    print("Private rehearsal state: " + str(state), flush=True)
    dc(state, "run", "--rm", "--no-deps", "-T", "secret-loader", data=archive.getvalue())
    dc(state, "up", "-d", "--no-build", "--pull", "never", "easyshell-mysql", "restore-mysql")
    wait_db(state, "easyshell-mysql")
    wait_db(state, "restore-mysql")
    sql(state, "easyshell-mysql", SCHEMA.read_text() + "\n" + SEED.read_text())
    if credential_libraries:
        credential_helper().seed(sys.modules[__name__], state, credential_libraries)
    columns = columns_for(state)
    before = snapshot(state, "easyshell-mysql", columns)
    private_write(state / "original-columns.json", json.dumps(columns, indent=2))
    private_write(state / "before.json", json.dumps(before, indent=2))
    dump = run(["docker", "exec", cid(state, "easyshell-mysql"), "sh", "-ec",
                'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysqldump -uroot --single-transaction --quick --routines --events --triggers --hex-blob --no-tablespaces --set-gtid-purged=OFF --databases easyshell'])
    private_write(state / "before.sql", dump)
    sql(state, "restore-mysql", dump.decode())
    if snapshot(state, "restore-mysql", columns) != before:
        raise ValueError("restored fixture differs")
    private_write(state / "prepare-result.json", json.dumps({"tables": 22, "seeded_rows": sum(map(len, before.values())),
        "backup_restore_equal": True, "current_candidate_tested": False, "original_image_tested": False,
        "dump_sha256": hashlib.sha256(dump).hexdigest()}, indent=2))
    dc(state, "stop", "easyshell-mysql", "restore-mysql")
    print("PASS: pure 22-table fixture seeded, dumped and restored with all original-column row hashes equal. Databases stopped.")
    return state


def candidate(state, server_ref, sandbox_ref):
    config = load(state)
    assert_owned(state)
    server_image = image_id(server_ref)
    sandbox_image = image_id(sandbox_ref)
    for key in ("chat_attachments", "restore_chat_attachments"):
        config["volumes"][key] = {"labels": {LABEL: state.name}}
    for service, key in (("attachment-files", "chat_attachments"), ("restore-attachment-files", "restore_chat_attachments")):
        config["services"][service] = {
            "image": config["services"]["easyshell-mysql"]["image"], "pull_policy": "never", "labels": {LABEL: state.name},
            "entrypoint": ["sh", "-ec"], "volumes": [key + ":/attachments"], "network_mode": "none", "stdin_open": True}
    config["services"]["easyshell-server"] = {
        "image": server_image, "pull_policy": "never", "labels": {LABEL: state.name},
        "environment": {"MYSQL_HOST": "easyshell-mysql", "MYSQL_PORT": "3306", "MYSQL_DATABASE": "easyshell", "MYSQL_USER": "root",
                        # The released 1.1.2 image and JDBC both used Asia/Shanghai.
                        "EASYSHELL_STORAGE_OFFSET": "+08:00",
                        "SPRING_PROFILES_ACTIVE": "workspace-final", "SPRING_FLYWAY_LOCATIONS": "classpath:db/finalmigration",
                        "SPRING_JPA_HIBERNATE_DDL_AUTO": "none", "SPRING_JPA_GENERATE_DDL": "false",
                        "REDIS_HOST": "easyshell-redis", "REDIS_PORT": "6379", "CODE_WORKER_ENABLED": "true", "CODE_WORKER_BACKEND": "lite",
                        "CODE_WORKER_ENDPOINT": "http://easyshell-code-sandbox:8080", "CODE_WORKER_API_KEY_FILE": "/run/secrets/code-sandbox-key",
                        "JAVA_OPTS": "-Xms128m -Xmx512m", "EASYSHELL_AI_ATTACHMENTS_DIRECTORY": "/var/lib/easyshell/chat-attachments"},
        "volumes": ["secrets:/secrets:ro", "sandbox_secrets:/run/secrets:ro", "chat_attachments:/var/lib/easyshell/chat-attachments"], "networks": ["proof"], "mem_limit": "1g", "cpus": 2}
    # Sandbox sees only its dedicated key volume (populated via loader), never server secrets.
    config["volumes"]["sandbox_secrets"] = {"labels": {LABEL: state.name}}
    config["services"]["sandbox-key-loader"] = {
        "image": config["services"]["easyshell-mysql"]["image"], "pull_policy": "never", "labels": {LABEL: state.name},
        "entrypoint": ["sh", "-ec", "umask 077; cp /secrets/code-sandbox-key /keys/code-sandbox-key; chown 65532:65532 /keys/code-sandbox-key; chmod 400 /keys/code-sandbox-key"],
        "volumes": ["secrets:/secrets:ro", "sandbox_secrets:/keys"], "network_mode": "none"}
    config["services"]["easyshell-code-sandbox"] = {
        "image": sandbox_image, "pull_policy": "never", "labels": {LABEL: state.name}, "user": "65532:65532",
        "environment": {"EASYSHELL_SANDBOX_KEY_FILE": "/run/secrets/code-sandbox-key", "EASYSHELL_SANDBOX_CONCURRENCY": "2", "EASYSHELL_SANDBOX_QUEUE": "8"},
        "volumes": ["sandbox_secrets:/run/secrets:ro", "sandbox_state:/var/lib/easyshell-code"],
        "networks": ["proof"], "read_only": True, "cap_drop": ["ALL"], "security_opt": ["no-new-privileges:true"],
        "mem_limit": "2g", "memswap_limit": "2g", "cpus": 2, "pids_limit": 256,
        "ulimits": {"nofile": {"soft": 1024, "hard": 1024}},
        "tmpfs": ["/tmp:rw,noexec,nosuid,nodev,size=128m,uid=65532,gid=65532,mode=0700"]}
    private_write(state / "compose.json", json.dumps(config, indent=2))
    expected_dump_hash = json.loads((state / "prepare-result.json").read_text())["dump_sha256"]
    if hashlib.sha256((state / "before.sql").read_bytes()).hexdigest() != expected_dump_hash:
        raise ValueError("original backup hash changed")
    # Synthetic file exercises storage durability, not an API-created attachment metadata row.
    fixture = b"synthetic attachment durability proof\x00\xff\n"
    fixture_archive = io.BytesIO()
    with tarfile.open(fileobj=fixture_archive, mode="w") as tar:
        info = tarfile.TarInfo("rehearsal-synthetic.bin")
        info.size = len(fixture)
        info.mode = 0o600
        tar.addfile(info, io.BytesIO(fixture))
    dc(state, "run", "--rm", "--no-deps", "-T", "attachment-files", "tar -C /attachments -xf -", data=fixture_archive.getvalue())
    dc(state, "run", "--rm", "--no-deps", "-T", "sandbox-key-loader")
    dc(state, "up", "-d", "--no-build", "--pull", "never", "easyshell-mysql", "easyshell-redis", "easyshell-code-sandbox")
    wait_db(state, "easyshell-mysql")
    columns = json.loads((state / "original-columns.json").read_text())
    before = json.loads((state / "before.json").read_text())
    container_jars = []
    for _ in range(120):
        sandbox_state = json.loads(run(["docker", "inspect", cid(state, "easyshell-code-sandbox")]))[0]["State"]
        if sandbox_state.get("Health", {}).get("Status") == "healthy":
            break
        if sandbox_state["Status"] == "exited":
            raise RuntimeError("isolated Sandbox exited before API probe; inspect private evidence")
        time.sleep(2)
    else:
        raise RuntimeError("isolated Sandbox health timeout")
    for attempt in range(2):
        dc(state, "up", "-d", "--no-deps", "--no-build", "--pull", "never", "easyshell-server")
        for _ in range(120):
            obj = json.loads(run(["docker", "inspect", cid(state, "easyshell-server")]))[0]
            if obj["State"].get("Health", {}).get("Status") == "healthy":
                break
            if obj["State"]["Status"] == "exited":
                raise RuntimeError("candidate exited; inspect private logs")
            time.sleep(2)
        else:
            raise RuntimeError("candidate health timeout")
        running_id = cid(state, "easyshell-server")
        running_image = json.loads(run(["docker", "inspect", running_id]))[0]["Image"]
        if running_image != server_image:
            raise ValueError("running candidate image differs")
        jar_hash = run(["docker", "exec", running_id, "sha256sum", "/opt/easyshell/app.jar"]).decode().split()[0]
        image_manifest = state / "candidate-image.json"
        if image_manifest.exists() and jar_hash != json.loads(image_manifest.read_text())["jar_sha256"]:
            raise ValueError("container JAR differs from verified snapshot")
        container_jars.append({"attempt": attempt, "container": running_id, "image": running_image, "jar_sha256": jar_hash})
        private_write(state / "container-jar-evidence.json", json.dumps(container_jars, indent=2))
        after = snapshot(state, "easyshell-mysql", columns, final_schema=True)
        # New default rows are allowed; every seeded original row must still match.
        for table, hashes in before.items():
            if table == "agent_definitions" and hashes:
                raise ValueError("nonempty agent_definitions needs explicit removed-budget-field comparison")
            if not set(hashes).issubset(after[table]):
                raise ValueError("original field retention failure: " + table)
        if sql(state, "easyshell-mysql", "SELECT storage_offset FROM storage_clock WHERE id=1;").strip() != b"+08:00":
            raise ValueError("historical storage clock changed")
        history = sql(state, "easyshell-mysql", "SELECT version,type,success FROM flyway_schema_history ORDER BY installed_rank;")
        if not history.strip() or any(not line.endswith(b"\t1") for line in history.splitlines()):
            raise ValueError("missing or unsuccessful migration history")
        private_write(state / f"history-{attempt}.txt", history)
        private_write(state / f"after-{attempt}.json", json.dumps(after, indent=2))
        if attempt and history != (state / "history-0.txt").read_bytes():
            raise ValueError("repeat startup changed migration history")
        # Login legitimately updates last_login_at; perform after retention comparisons.
        if attempt == 1 and (state / "credential-fixture").is_dir():
            count_query = "SELECT (SELECT COUNT(*) FROM ai_chat_session),(SELECT COUNT(*) FROM ai_chat_message),(SELECT COUNT(*) FROM ai_chat_submission);"
            counts_before = sql(state, "easyshell-mysql", count_query)
            credential_helper().verify(sys.modules[__name__], state)
            if sql(state, "easyshell-mysql", count_query) != counts_before:
                raise ValueError("no-execution HTTP smoke changed chat/session/submission counts")
        dc(state, "stop", "easyshell-server")
        actual = dc(state, "run", "--rm", "--no-deps", "-T", "attachment-files", "cat /attachments/rehearsal-synthetic.bin")
        if actual != fixture:
            raise ValueError("attachment file changed after candidate startup")
        if attempt == 0:
            # Force container replacement, not merely restart, to exercise writable-layer loss.
            dc(state, "rm", "-f", "easyshell-server")
    attachment_archive = dc(state, "run", "--rm", "--no-deps", "-T", "attachment-files", "tar -C /attachments -cf - .")
    private_write(state / "chat_attachments.tar", attachment_archive)
    dc(state, "run", "--rm", "--no-deps", "-T", "restore-attachment-files", "tar -C /attachments -xf -", data=attachment_archive)
    restored = dc(state, "run", "--rm", "--no-deps", "-T", "restore-attachment-files", "cat /attachments/rehearsal-synthetic.bin")
    if restored != fixture:
        raise ValueError("attachment archive restore differs")
    if hashlib.sha256((state / "before.sql").read_bytes()).hexdigest() != expected_dump_hash:
        raise ValueError("original backup changed during candidate rehearsal")
    api_result = json.loads((state / "credential-api-result.json").read_text()) if (state / "credential-api-result.json").exists() else None
    private_write(state / "candidate-result.json", json.dumps({"overall_pass": True, "server_image": server_image, "sandbox_image": sandbox_image,
        "container_jar_evidence": container_jars, "credential_and_http_smoke": api_result,
        "retention_equal": True, "repeat_history_equal": True, "original_image_tested": False,
        "profile": "workspace-final", "migration_location": "classpath:db/finalmigration", "ddl_auto": "none",
        "intentional_removed_columns": ["agent_definitions.max_iterations (fixture table empty)"],
        "before_dump_sha256": expected_dump_hash,
        "attachment_recreate_restore_equal": True, "attachment_fixture_sha256": hashlib.sha256(fixture).hexdigest()}, indent=2))
    print("PASS: candidate direct migration and repeated startup retain seeded original fields/history. No original-image or UI proof implied.")


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["prepare", "candidate", "cleanup"])
    parser.add_argument("--state", type=Path)
    parser.add_argument("--base", type=Path, default=Path("/tmp/opencode"))
    parser.add_argument("--server-image")
    parser.add_argument("--sandbox-image", default="easyshell-code-sandbox:lite")
    parser.add_argument("--credential-libraries", type=Path, help="prepare only: audited released dependency jars for BCrypt/crypto fixture")
    args = parser.parse_args()
    if args.action == "prepare":
        prepare(args.base.resolve(), args.credential_libraries)
        return
    if not args.state:
        parser.error("--state required")
    state = args.state.resolve()
    load(state)
    assert_owned(state)
    try:
        if args.action == "candidate":
            if not args.server_image or not args.server_image.startswith("sha256:"):
                parser.error("--server-image must be the immutable local sha256 image ID supplied by main agent")
            candidate(state, args.server_image, args.sandbox_image)
        else:
            dc(state, "down", "--volumes", "--remove-orphans")
            print("Removed only rehearsal project resources; private evidence retained at " + str(state))
    finally:
        if args.action == "candidate":
            private_write(state / "candidate-logs.txt", dc(state, "logs", "--no-color"))
            dc(state, "stop")


if __name__ == "__main__":
    main()
