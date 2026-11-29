"""SEC-10 deterministic supervisor gaps around budgets, HTTP admission and restart.

The real-container proof supplies cgroup, read-only rootfs and network evidence;
these tests lock the parts that can be asserted without Docker on every run.
"""

import concurrent.futures
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import sys
import tempfile
import threading
import time
import unittest
import uuid
from unittest import mock

from lite.supervisor import (COMMAND, DEFAULT_TASK_HEAP_MB, MAX_PIPE, Server, Service,
                             build_command, run_child, task_heap_mb, wire)


def value(**updates):
    result = {"requestId": str(uuid.uuid4()), "language": "javascript",
              "source": "function main(input){return input}", "input": {"x": 1}, "timeoutMs": 100}
    result.update(updates)
    return result


def process_gone(pid):
    """A killed descendant may be a short-lived zombie before init reaps it."""
    try:
        state = Path(f"/proc/{pid}/stat").read_text().split()[2]
        return state == "Z"
    except FileNotFoundError:
        return True


class TaskHeapTests(unittest.TestCase):
    def test_command_has_one_bounded_selectable_heap(self):
        self.assertIn("-Xmx256m", COMMAND)
        self.assertEqual(COMMAND[0], "/opt/java/openjdk/bin/java")
        self.assertIn("-Xmx128m", build_command(128))
        self.assertNotIn("-Xmx256m", build_command(128))
        for invalid in (63, 513, True, "128", 128.0, None):
            with self.assertRaises(ValueError):
                build_command(invalid)

    def test_environment_heap_defaults_and_fails_closed(self):
        with mock.patch.dict(os.environ, {}, clear=True):
            self.assertEqual(task_heap_mb(), DEFAULT_TASK_HEAP_MB)
        with mock.patch.dict(os.environ, {"EASYSHELL_CODE_TASK_HEAP_MB": "128"}):
            self.assertEqual(task_heap_mb(), 128)
        for invalid in ("", "63", "513", "128m", "-1", "1e2", "999", "abc", "128 "):
            with mock.patch.dict(os.environ, {"EASYSHELL_CODE_TASK_HEAP_MB": invalid}):
                with self.assertRaises(ValueError):
                    task_heap_mb()
        with mock.patch.dict(os.environ, {"EASYSHELL_CODE_TASK_HEAP_MB": "128"}):
            self.assertEqual(task_heap_mb("256"), 256)


class ProcessTreeTests(unittest.TestCase):
    def test_cancel_kills_the_whole_process_group(self):
        with tempfile.TemporaryDirectory() as directory:
            parent_file = Path(directory) / "parent.pid"
            child_file = Path(directory) / "child.pid"
            child_code = (f"import os,time;open({str(child_file)!r},'w').write(str(os.getpid()));"
                          "time.sleep(20)")
            program = (
                "import os,subprocess,sys,time\n"
                f"child=subprocess.Popen([sys.executable,'-c',{child_code!r}])\n"
                f"open({str(parent_file)!r},'w').write(str(os.getpid()))\n"
                "time.sleep(20)\n"
            )
            cancel = threading.Event()
            with concurrent.futures.ThreadPoolExecutor() as pool:
                future = pool.submit(run_child,
                                     {"language": "javascript", "source": "", "input": None, "timeoutMs": 100},
                                     cancel, command=(sys.executable, "-c", program), budget=5)
                end = time.monotonic() + 3
                while not (parent_file.exists() and child_file.exists()) and time.monotonic() < end:
                    threading.Event().wait(.01)
                self.assertTrue(parent_file.exists())
                self.assertTrue(child_file.exists())
                parent, child = int(parent_file.read_text()), int(child_file.read_text())
                cancel.set()
                self.assertEqual(future.result()["status"], "cancelled")
            end = time.monotonic() + 3
            while not (process_gone(parent) and process_gone(child)) and time.monotonic() < end:
                threading.Event().wait(.02)
            self.assertTrue(process_gone(parent), "guest process was not reaped")
            self.assertTrue(process_gone(child), "descendant escaped the process group kill")


class HttpService:
    def __init__(self, service, token=b"a" * 40):
        self.service, self.server, self.token = service, Server(("127.0.0.1", 0), service, token, "server"), token
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def request(self, method, path, body=None, auth=True):
        client = HTTPConnection(*self.server.server_address, timeout=6)
        headers = {"Content-Type": "application/json"}
        if auth:
            headers["X-EasyShell-Code-Key"] = self.token.decode()
        client.request(method, path, body, headers)
        response = client.getresponse()
        result = response.status, json.loads(response.read())
        client.close()
        return result

    def post(self, item):
        return self.request("POST", "/internal/v1/code-executions", wire(item))

    def get(self, key):
        return self.request("GET", "/internal/v1/code-executions/" + key)

    def delete(self, key):
        return self.request("DELETE", "/internal/v1/code-executions/" + key)

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()


class HttpBoundTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.path = str(Path(self.temp.name) / "tasks.sqlite")
        self.services = []

    def tearDown(self):
        for service in self.services:
            service.close()
        self.temp.cleanup()

    def service(self, **kwargs):
        service = Service(self.path, **kwargs)
        service.ready = True
        self.services.append(service)
        return service

    def test_two_running_eight_queued_and_eleventh_rejected(self):
        release = threading.Event()
        started = []
        def runner(payload, cancel):
            started.append(payload["input"])
            release.wait(5)
            return {"status": "succeeded", "output": payload["input"]}
        service = self.service(concurrency=2, queue_size=8, queue_wait=2, runner=runner)
        api = HttpService(service)
        items = [value(input=i) for i in range(10)]
        try:
            with concurrent.futures.ThreadPoolExecutor(max_workers=10) as pool:
                futures = [pool.submit(api.post, item) for item in items[:2]]
                end = time.monotonic() + 3
                while len(started) != 2 and time.monotonic() < end:
                    threading.Event().wait(.01)
                self.assertEqual(len(started), 2)
                futures += [pool.submit(api.post, item) for item in items[2:]]
                end = time.monotonic() + 3
                while len(service.jobs) != 10 and time.monotonic() < end:
                    threading.Event().wait(.01)
                self.assertEqual(len(service.jobs), 10)
                self.assertEqual(service.running, 2)
                statuses = [api.get(item["requestId"])[1]["status"] for item in items]
                self.assertEqual(statuses.count("running"), 2)
                self.assertEqual(statuses.count("queued"), 8)
                status, body = api.post(value(input="rejected"))
                self.assertEqual(status, 429)
                self.assertEqual(body["errorCode"], "RATE_LIMITED")
                release.set()
                results = [future.result() for future in futures]
            self.assertTrue(all(status == 200 for status, _ in results))
            self.assertEqual(sorted(body["output"] for _, body in results), list(range(10)))
            self.assertEqual(len(started), 10)
        finally:
            release.set()
            api.close()

    def test_restart_marks_inflight_unknown_and_never_redistributes(self):
        first = self.service(runner=lambda *_: {"status": "succeeded", "output": 1})
        running, queued = value(), value()
        with first.lock:
            first._insert(running["requestId"], None, "server", "running")
            first._insert(queued["requestId"], None, "server", "queued")
        first.close()
        self.services.remove(first)
        calls = []
        restarted = self.service(runner=lambda payload, cancel: calls.append(payload) or
                                 {"status": "succeeded", "output": 2})
        api = HttpService(restarted)
        try:
            for item in (running, queued):
                self.assertEqual(api.get(item["requestId"]),
                                 (503, {"requestId": item["requestId"], "status": "failed",
                                        "errorCode": "CODE_EXECUTION_UNCERTAIN"}))
            self.assertEqual(api.delete(running["requestId"]),
                             (503, {"requestId": running["requestId"], "status": "failed",
                                    "errorCode": "CODE_EXECUTION_UNCERTAIN"}))
            self.assertEqual(api.post(running),
                             (503, {"requestId": running["requestId"], "status": "failed",
                                    "errorCode": "CODE_EXECUTION_UNCERTAIN"}))
            self.assertEqual(calls, [])
            fresh = value()
            self.assertEqual(api.post(fresh), (200, {"requestId": fresh["requestId"],
                                                     "status": "succeeded", "output": 2}))
            self.assertEqual(len(calls), 1)
        finally:
            api.close()

    def test_request_digest_binding_and_cache_reuse(self):
        calls = []
        service = self.service(runner=lambda payload, cancel: calls.append(payload) or
                               {"status": "succeeded", "output": time.monotonic()})
        api = HttpService(service)
        item = value()
        try:
            first_status, first = api.post(item)
            second_status, second = api.post(item)
            self.assertEqual(first_status, 200)
            self.assertEqual(second_status, 200)
            self.assertEqual(first, second)
            self.assertEqual(len(calls), 1)
            changed = dict(item, source="function main(input){return 2}")
            self.assertEqual(api.post(changed), (409, {"requestId": item["requestId"],
                                                       "status": "failed", "errorCode": "INVALID_REQUEST"}))
            self.assertEqual(len(calls), 1)
        finally:
            api.close()


class PayloadLimitTests(unittest.TestCase):
    def test_oversized_child_payload_never_spawns(self):
        payload = {"language": "javascript", "source": "x" * (MAX_PIPE + 1), "input": None, "timeoutMs": 100}
        with mock.patch("lite.supervisor.subprocess.Popen") as popen:
            self.assertEqual(run_child(payload, threading.Event()),
                             {"status": "failed", "errorCode": "INPUT_TOO_LARGE"})
            popen.assert_not_called()


if __name__ == "__main__":
    unittest.main()
