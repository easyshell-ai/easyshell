#!/usr/bin/python3
"""Healthcheck reads the credential from file, never command arguments or logs."""
import http.client
import json
import os
import sys

try:
    with open(os.environ.get("EASYSHELL_SANDBOX_KEY_FILE", "/run/secrets/code-sandbox-key"), "rb") as stream:
        token = stream.read(257).strip().decode("ascii")
    connection = http.client.HTTPConnection("127.0.0.1", 8080, timeout=2)
    connection.request("GET", "/internal/v1/code-health", headers={"X-EasyShell-Code-Key": token})
    response = connection.getresponse()
    result = json.loads(response.read(256))
    connection.close()
    sys.exit(0 if response.status == 200 and result == {"status": "ready", "policyVerified": True} else 1)
except Exception:
    sys.exit(1)
