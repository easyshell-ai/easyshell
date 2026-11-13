#!/usr/bin/python3
"""Exec directly so the supervisor remains container PID 1."""
import os

os.execv("/usr/bin/python3", ["/usr/bin/python3", "-I", "/opt/code-worker/lite/supervisor.py"])
