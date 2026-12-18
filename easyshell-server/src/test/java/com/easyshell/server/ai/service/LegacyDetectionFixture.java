package com.easyshell.server.ai.service;

/** Archived task content used only to verify the legacy fingerprint. */
final class LegacyDetectionFixture {
    private LegacyDetectionFixture() {}

    static final String DETECTION_SCRIPT = """
            #!/bin/bash
            echo "===DETECTION_START==="
            echo "--- SOFTWARE ---"
            for svc in nginx apache2 httpd mysql mysqld mariadb postgres postgresql java php-fpm node python3 redis-server mongod docker; do
                pid=$(pgrep -x "$svc" 2>/dev/null | head -1)
                if [ -z "$pid" ]; then
                    pid=$(pgrep -f "^/.*/$svc" 2>/dev/null | head -1)
                fi
                if [ -n "$pid" ]; then
                    ver=""
                    ports=""
                    stype="service"
                    case "$svc" in
                        nginx) ver=$(nginx -v 2>&1 | sed 's/.*\\///' | head -1); stype="service" ;;
                        apache2|httpd) ver=$(apache2 -v 2>/dev/null | head -1 || httpd -v 2>/dev/null | head -1); stype="service" ;;
                        mysql|mysqld|mariadb) ver=$(mysql --version 2>/dev/null | grep -oP '\\d+\\.\\d+\\.\\d+' | head -1); stype="database" ;;
                        postgres|postgresql) ver=$(postgres --version 2>/dev/null | grep -oP '\\d+\\.\\d+' | head -1 || psql --version 2>/dev/null | grep -oP '\\d+\\.\\d+' | head -1); stype="database" ;;
                        java) ver=$(java -version 2>&1 | head -1 | grep -oP '"[^"]+"' | tr -d '"'); stype="runtime" ;;
                        php-fpm) ver=$(php -v 2>/dev/null | head -1 | grep -oP '\\d+\\.\\d+\\.\\d+'); stype="runtime" ;;
                        node) ver=$(node --version 2>/dev/null | tr -d 'v'); stype="runtime" ;;
                        python3) ver=$(python3 --version 2>&1 | grep -oP '\\d+\\.\\d+\\.\\d+'); stype="runtime" ;;
                        redis-server) ver=$(redis-server --version 2>/dev/null | grep -oP 'v=\\K[\\d.]+'); stype="database" ;;
                        mongod) ver=$(mongod --version 2>/dev/null | grep -oP 'v\\K[\\d.]+' | head -1); stype="database" ;;
                        docker) ver=$(docker --version 2>/dev/null | grep -oP '\\d+\\.\\d+\\.\\d+'); stype="container_engine" ;;
                    esac
                    ports=$(ss -tlnp 2>/dev/null | grep "pid=$pid" | awk '{print $4}' | grep -oP '\\d+$' | sort -u | tr '\\n' ',' | sed 's/,$//')
                    echo "SW|$svc|$ver|$stype|$pid|$ports"
                fi
            done
            echo "--- DOCKER_CONTAINERS ---"
            if command -v docker &> /dev/null && docker info &>/dev/null; then
                docker ps -a --format '{{.Names}}|{{.Image}}|{{.Status}}|{{.Ports}}' 2>/dev/null
            else
                echo "NO_DOCKER"
            fi
            echo "===DETECTION_END==="
            """;
}
