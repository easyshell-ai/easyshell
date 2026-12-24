"""Resolve legacy storage clocks before Compose stops any writers."""

import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile


SETTING = "EASYSHELL_STORAGE_OFFSET"
CONFIRM = "EASYSHELL_UPGRADE_STORAGE_OFFSET"
# Reviewed OCI indexes, shared with the release rehearsal. Tags are mutable.
LEGACY_SERVERS = {
    "2.0.3": ("53ac7b0c5396444efdde155947abf47f40f78dbeb618da2d43ccbbe50ab8a14d", "+08:00"),
    "2.0.5": ("4140f326d9306cf2c3660a57523b09abf2808f0a21b7f9770145924a4ae6ff60", "+08:00"),
    "2.0.6": ("8425c00ce9328b00f4ad57970084f64c1a9ef4c29dd7051d19bc2fd1d1011aa9", "+08:00"),
    "2.0.7": ("cc1e7ac27a26bd9cfdfc993431a7bddca4c0ff9c74298afb838d202ad2cd9e50", "+08:00"),
}


def message(zh, en):
    return zh if os.environ.get("LANG", "").startswith("zh") else en


def validate(value):
    if not re.fullmatch(r"([+-](0[0-9]|1[0-3]):[0-5][0-9]|\+14:00)", value) or value == "-00:00":
        raise SystemExit(f"{SETTING}: expected -13:59 through +14:00 (UTC: +00:00)")
    return value


def docker(*args):
    return subprocess.check_output(["docker", *args], stderr=subprocess.DEVNULL,
                                   stdin=subprocess.DEVNULL, encoding="utf-8").rstrip("\n")


def stock_clock(server):
    container = json.loads(docker("inspect", "--format", "{{json .}}", server))
    config = container["Config"]
    env = dict(entry.split("=", 1) for entry in config["Env"] if "=" in entry)
    pin = LEGACY_SERVERS.get(env.get("EASYSHELL_VERSION"))
    if not pin or config["Entrypoint"] != ["/opt/easyshell/scripts/server-entrypoint.sh"] or config.get("Cmd"):
        return None
    if any(key.startswith(("SPRING_DATASOURCE_", "SPRING_CONFIG_", "SPRING_JPA_PROPERTIES_"))
           or key in {"TZ", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS",
                      "SPRING_APPLICATION_JSON", SETTING} for key in env):
        return None
    if env.get("SPRING_PROFILES_ACTIVE") != "workspace-final" or any(
            not arg.startswith(("-Xms", "-Xmx", "-XX:")) for arg in env.get("JAVA_OPTS", "").split()):
        return None
    if any(mount["Type"] == "bind" or mount["Destination"] in {"/etc", "/etc/localtime", "/etc/timezone",
           "/opt/easyshell", "/opt/easyshell/config", "/config"} for mount in container["Mounts"]):
        return None
    digests = json.loads(docker("image", "inspect", "--format", "{{json .RepoDigests}}", container["Image"]))
    if any(ref.endswith("@sha256:" + pin[0]) for ref in digests or []):
        return pin[1]
    return None


def corroborated(query, offset):
    # Agent.observeRegistration and observeHeartbeat write both representations
    # from one Instant. DATETIME arithmetic here never uses the MySQL session zone.
    columns = query("""SELECT COUNT(*) FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='agent' AND (
            (column_name IN ('registered_at','last_heartbeat') AND data_type='datetime')
            OR (column_name IN ('registered_epoch_ms','last_heartbeat_epoch_ms') AND data_type='bigint'))""")
    if columns != "4":
        return False
    minutes = (int(offset[1:3]) * 60 + int(offset[4:])) * (-1 if offset[0] == "-" else 1)
    result = query(f"""SELECT COUNT(*), SUM(CASE WHEN
            ABS(TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', local_time)
                - CAST(epoch_ms AS DECIMAL(22,0)) * 1000 - ({minutes}) * 60000000) <= 1000
            THEN 1 ELSE 0 END)
        FROM (
            SELECT registered_at AS local_time, registered_epoch_ms AS epoch_ms FROM agent
            UNION ALL SELECT last_heartbeat, last_heartbeat_epoch_ms FROM agent
        ) observations WHERE epoch_ms IS NOT NULL""")
    total, matching = result.split("\t")
    if int(total) == 0:
        return False
    if total != matching:
        raise SystemExit(message(
            f"历史 Agent 时间与官方默认值不一致。请核对原数据库后使用 {CONFIRM} 或在 .env 设置 {SETTING}。",
            f"Historical Agent timestamps disagree with the stock clock. Review the database before setting "
            f"{CONFIRM} or persisting {SETTING} in .env."))
    return True


def choose(interactive):
    if not interactive or not sys.stdin.isatty():
        raise SystemExit(message(
            f"无法核实历史时间。请在终端交互升级，或核实后设置 {CONFIRM}=±HH:MM 重试。也可在安装目录 .env 配置 {SETTING}。",
            f"Cannot verify historical time. Retry interactively, set {CONFIRM}=±HH:MM after verification, "
            f"or persist {SETTING} in the installation .env."))
    print(message(
        "无法自动核实历史数据库时间。仅当历史数据一直使用官方默认上海时间时输入 1（+08:00）。\n"
        "自定义部署请输入已核实的固定偏移（如 +05:45，UTC 为 +00:00）。将写入安装目录 .env。回车取消：",
        "Cannot verify historical timestamps. Enter 1 only if the database has always used the stock Shanghai clock (+08:00).\n"
        "Otherwise enter the verified fixed offset (e.g. +05:45, UTC +00:00). Saves to the installation .env. Enter cancels: "),
        file=sys.stderr, end="", flush=True)
    answer = sys.stdin.readline().strip()
    if not answer:
        raise SystemExit(message("已取消升级。", "Upgrade cancelled."))
    return "+08:00" if answer == "1" else validate(answer)


def resolve(mysql, database, server, configured, interactive):
    def query(sql):
        return docker("exec", mysql, "sh", "-ec", 'export MYSQL_PWD="$(cat /secrets/db_password)"; '
                      'exec mysql -uroot --database "$1" -Nse "$2"', "sh", database, sql)

    if configured is not None:
        validate(configured)
    exists = query("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='storage_clock'")
    if exists not in {"0", "1"}:
        raise SystemExit("Invalid storage clock census")
    bound = validate(query("SELECT storage_offset FROM storage_clock WHERE id=1")) if exists == "1" else None
    requested = validate(os.environ[CONFIRM]) if CONFIRM in os.environ else None
    if len({item for item in (configured, bound, requested) if item is not None}) > 1:
        raise SystemExit(f"{SETTING} conflicts with the stored database clock or {CONFIRM}")
    if configured or bound == "+00:00":
        return None
    if bound or requested:
        return bound or requested
    stock = stock_clock(server)
    if stock and corroborated(query, stock):
        print(message("已核对官方镜像和历史 Agent 时间。", "Verified the release image and historical Agent timestamps."),
              file=sys.stderr)
        return stock
    return choose(interactive)


def persist(path, offset):
    try:
        info = path.lstat()
    except FileNotFoundError:
        info = None
    if info and (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1):
        raise SystemExit("Refusing to replace a linked or non-regular .env")
    data = path.read_bytes() if info else b""
    if re.search(rb"(?m)^[ \t]*(?:export[ \t]+)?EASYSHELL_STORAGE_OFFSET\b", data):
        raise SystemExit(f"Check existing {SETTING} in {path}; Compose did not resolve it")
    with tempfile.TemporaryDirectory(dir=path.parent) as work:
        temp = Path(work) / ".env"
        with temp.open("xb") as out:
            os.fchmod(out.fileno(), 0o600)
            if info:
                os.fchown(out.fileno(), info.st_uid, info.st_gid)
            out.write(data)
            if data and not data.endswith(b"\n"):
                out.write(b"\n")
            out.write(f"{SETTING}={offset}\n".encode())
            out.flush()
            os.fsync(out.fileno())
        current = path.lstat() if path.exists() or path.is_symlink() else None
        if current != info or (info and current.st_ctime_ns != info.st_ctime_ns):
            raise SystemExit("Installation .env changed during upgrade")
        os.replace(temp, path)


if __name__ == "__main__":
    try:
        if sys.argv[1] == "save":
            persist(Path(sys.argv[2]) / ".env", validate(sys.argv[3]))
        else:
            _, _, mysql, db, server, value, mode = sys.argv
            print(resolve(mysql, db, server, json.loads(value), mode == "apply") or "")
    except (OSError, subprocess.CalledProcessError, KeyError, TypeError, ValueError):
        raise SystemExit("Cannot verify or save the storage clock; check Docker, MySQL and installation .env access")
