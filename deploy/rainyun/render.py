#!/usr/bin/env python3
"""Render the RainYun RCA release payload from a verified image lock."""

import argparse
import json
from pathlib import Path
import re


ROOT = Path(__file__).resolve().parent
PRODUCT_IMAGES = {
    "web": "easyshell-web",
    "server": "easyshell-server",
    "sandbox": "easyshell-code-sandbox",
}
INSTALL_LIMITS = {
    "web": (500, 256),
    "server": (500, 768),
    "mysql": (500, 768),
    "redis": (500, 256),
}
COMPOSE_SERVICE_HOSTS = {
    "EASYSHELL_SERVER_HOST": "server",
    "MYSQL_HOST": "mysql",
    "REDIS_HOST": "redis",
}


def load_release(path):
    release = json.loads(path.read_text(encoding="utf-8"))
    version = release["version"]
    if not re.fullmatch(r"\d+\.\d+\.\d+", version):
        raise ValueError("Expected a stable EasyShell version (major.minor.patch)")
    if not re.fullmatch(r"[0-9a-f]{40}", release["source_commit"]) or release["workflow_run"] <= 0:
        raise ValueError("The release lock must record the verified build commit and run")

    images = release["images"]
    for name, repository in PRODUCT_IMAGES.items():
        prefix = f"docker.io/laolupaojiao/{repository}:{version}"
        if not re.fullmatch(re.escape(prefix) + r"@sha256:[0-9a-f]{64}", images[name]):
            raise ValueError(f"{name} must use a pinned official image for {version}")
    for name in ("mysql", "redis"):
        pattern = rf"docker\.io/library/{name}:[0-9][a-zA-Z0-9._-]*@sha256:[0-9a-f]{{64}}"
        if not re.fullmatch(pattern, images[name]):
            raise ValueError(f"{name} must use a pinned official image")
    return release


def container(name, image, cpu, memory, env=None, volumes=None, services=None):
    startup = (ROOT / "start" / f"{name}.sh").read_text(encoding="utf-8")
    if name != "web":
        startup = (ROOT / "start" / "common.sh").read_text(encoding="utf-8") + "\n" + startup
    return {
        "name": name,
        "image": image,
        "resource_request": {"min_cpu": cpu, "min_memory": memory},
        "command": ["/bin/sh", "-c"],
        "args": [startup],
        "scripts": {},
        "env": [{"key": key, "value": value} for key, value in (env or {}).items()],
        "volume_mounts": [
            {"name": key, "sub_path": key, "mount_path": path, "mount_content_type": "dir"}
            for key, path in (volumes or {}).items()
        ],
        "services": services or [],
    }


def service(name, label, port, access="internal"):
    return {
        "name": name, "label": label, "type": access, "protocol": "tcp",
        "internal_port": str(port), "external_port": str(port),
    }


def render(release):
    images = release["images"]
    return {
        "version": release["version"],
        "options": [{
            "env_key": "EASYSHELL_SETUP_TOKEN",
            "label": "首次安装令牌（32–96 字符）",
            "type": "password",
            "required": True,
        }],
        "container_templates": [
            container("web", images["web"], 500, 256, env={
                "EASYSHELL_SERVER_HOST": "${rca_svc_server_backend}",
            }, services=[service("webui", "EasyShell 管理界面", 80, "https")]),
            container("server", images["server"], 500, 512, env={
                "MYSQL_HOST": "${rca_svc_mysql_database}", "MYSQL_PORT": "3306", "MYSQL_DATABASE": "easyshell",
                "MYSQL_USER": "easyshell", "REDIS_HOST": "${rca_svc_redis_cache}", "REDIS_PORT": "6379",
                "REDIS_USERNAME": "easyshell", "SPRING_PROFILES_ACTIVE": "workspace-final",
                "SPRING_FLYWAY_LOCATIONS": "classpath:db/finalmigration",
                "SPRING_JPA_HIBERNATE_DDL_AUTO": "none", "SPRING_JPA_GENERATE_DDL": "false",
                "EASYSHELL_SETUP_TOKEN": "",
                "EASYSHELL_AI_ATTACHMENTS_DIRECTORY": "/es/attachments",
                "EASYSHELL_SECURITY_REPORT_DIR": "/es/reports",
                "EASYSHELL_PROVISION_RUNTIME_DIR": "/es/runtime",
                # RCA has no per-container security context in its public schema.
                "CODE_WORKER_ENABLED": "false",
                "JAVA_OPTS": "-Xms128m -Xmx512m -XX:+ExitOnOutOfMemoryError",
            }, volumes={
                "server-secrets": "/secrets", "db-app-secret": "/db-app-secret",
                "redis-secret": "/redis-secret", "attachments": "/es/attachments",
                "security-reports": "/es/reports",
                "provision-runtime": "/es/runtime",
            }, services=[service("backend", "EasyShell 后端", 18080)]),
            container("mysql", images["mysql"], 500, 512, env={
                "MYSQL_DATABASE": "easyshell", "MYSQL_USER": "easyshell", "MYSQL_ROOT_HOST": "localhost",
            }, volumes={
                "mysql84-data": "/var/lib/mysql", "db-root-secret": "/db-root-secret",
                "db-app-secret": "/db-app-secret",
            }, services=[service("database", "EasyShell MySQL", 3306)]),
            container("redis", images["redis"], 500, 256, volumes={
                "redis-data": "/data", "redis-secret": "/redis-secret",
            }, services=[service("cache", "EasyShell Redis", 6379)]),
        ],
    }


def yaml_scalar(value):
    return json.dumps(str(value), ensure_ascii=False)


def render_compose(release, *, for_rca_import=False):
    rca_release = render(release)
    lines = ["services:"]
    for app in rca_release["container_templates"]:
        name = app["name"]
        minimum = app["resource_request"]
        # The RCA editor can only display its preset requests, such as 512 MiB, not a 768 MiB install limit.
        if for_rca_import:
            cpu, memory = minimum["min_cpu"], minimum["min_memory"]
        else:
            cpu, memory = INSTALL_LIMITS[name]
        cpu_limit = yaml_scalar(f"{cpu / 1000:g}")
        memory_limit = yaml_scalar(f"{memory}M")
        cpu_request = yaml_scalar(f"{minimum['min_cpu'] / 1000:g}")
        memory_request = yaml_scalar(f"{minimum['min_memory']}M")
        startup = app["args"][0]
        # Docker Compose unescapes $$ before execution; the RCA importer stores YAML values as-is.
        if not for_rca_import:
            startup = startup.replace("$", "$$")
        lines.extend((
            f"  {name}:",
            f"    image: {yaml_scalar(app['image'])}",
            "    restart: unless-stopped",
            "    entrypoint: [\"/bin/sh\", \"-c\"]",
            f"    command: [{yaml_scalar(startup)}]",
        ))
        if name == "web":
            lines.extend((
                "    ports:",
                "      - \"80\"",
            ))
        else:
            lines.append("    expose:")
            lines.extend(f"      - {yaml_scalar(item['internal_port'])}" for item in app["services"])
        lines.extend((
            f"    cpus: {cpu_limit}",
            f"    mem_limit: {memory_limit}",
            f"    mem_reservation: {memory_request}",
            "    deploy:",
            "      resources:",
            "        limits:",
            f"          cpus: {cpu_limit}",
            f"          memory: {memory_limit}",
            "        reservations:",
            f"          cpus: {cpu_request}",
            f"          memory: {memory_request}",
        ))
        if name == "server":
            # On first boot MySQL must initialize before the JVM can run migrations.
            lines.extend(("    healthcheck:", "      start_period: 5m"))
        if app["env"]:
            lines.append("    environment:")
            for item in app["env"]:
                key = item["key"]
                value = item["value"]
                if not for_rca_import:
                    if key == "EASYSHELL_SETUP_TOKEN":
                        value = "${EASYSHELL_SETUP_TOKEN}"
                    else:
                        value = COMPOSE_SERVICE_HOSTS.get(key, value)
                lines.append(f"      {key}: {yaml_scalar(value)}")
        if app["volume_mounts"]:
            lines.append("    volumes:")
            lines.extend(
                f"      - {yaml_scalar(mount['name'] + ':' + mount['mount_path'])}"
                for mount in app["volume_mounts"]
            )
        lines.append("")
    lines.extend(("volumes:",))
    volume_names = [
        mount["name"]
        for app in rca_release["container_templates"]
        for mount in app["volume_mounts"]
    ]
    lines.extend(f"  {name}: {{}}" for name in dict.fromkeys(volume_names))
    lines.append("")
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("release_lock", type=Path)
    parser.add_argument("--format", choices=("compose", "rca", "rca-import"), default="compose")
    args = parser.parse_args()
    try:
        release = load_release(args.release_lock)
        if args.format == "rca":
            output = json.dumps(render(release), ensure_ascii=False, indent=2) + "\n"
        else:
            output = render_compose(release, for_rca_import=args.format == "rca-import")
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.error(str(error))
    print(output, end="")


if __name__ == "__main__":
    main()
