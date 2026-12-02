import concurrent.futures
from contextlib import redirect_stderr
from http.client import HTTPConnection
import io
import json
import os
from pathlib import Path
import signal
import socket
import sqlite3
import sys
import tempfile
import threading
import time
import unittest
import uuid
from unittest import mock

from lite.supervisor import (ApiError, COMMAND, MAX_PIPE, Server, Service, load_token, main,
                             no_new_privs, request, run_child, runtime_probes, startup_checks, wire)


def value(**updates):
    result = {"requestId": str(uuid.uuid4()), "language": "javascript",
              "source": "function main(input){return input}", "input": {"x": 1}, "timeoutMs": 100}
    result.update(updates)
    return result


def fake_child(program, payload=None, budget=1, cancel=None):
    return run_child(payload or {"language": "javascript", "source": "", "input": None, "timeoutMs": 100},
                     cancel or threading.Event(), command=(sys.executable, "-c", program), budget=budget)


class ChildTests(unittest.TestCase):
    def test_startup_requires_policy_and_probes(self):
        status = "CapEff:\t0\nCapPrm:\t0\nCapInh:\t0\nCapBnd:\t0\nNoNewPrivs:\t1\n"
        def open_file(path, **kwargs):
            import io
            return io.StringIO(status if path == "/proc/self/status" else "25.2.4\njs\npython\n")
        with mock.patch("lite.supervisor.os.getpid", return_value=1), \
                mock.patch("lite.supervisor.os.getuid", return_value=65532), \
                mock.patch("lite.supervisor.os.geteuid", return_value=65532), \
                mock.patch("builtins.open", side_effect=open_file), \
                mock.patch("lite.supervisor.subprocess.run", return_value=mock.Mock(stderr=b'openjdk version "21.0.9"')), \
                mock.patch("lite.supervisor.run_child", side_effect=[
                    {"status": "succeeded", "output": True},
                    {"status": "succeeded", "output": True},
                    {"status": "failed", "errorCode": "EXECUTION_FAILED"}]) as child:
            startup_checks(deep=True)
            self.assertEqual(child.call_count, 3)
            child.side_effect = None
            child.return_value = {"status": "succeeded", "output": False}
            with self.assertRaises(RuntimeError):
                startup_checks(deep=True)

    def test_startup_skips_expensive_probes_by_default(self):
        status = "CapEff:\t0\nCapPrm:\t0\nCapInh:\t0\nCapBnd:\t0\nNoNewPrivs:\t1\n"
        def open_file(path, **kwargs):
            import io
            return io.StringIO(status if path == "/proc/self/status" else "25.2.4\njs\npython\n")
        with mock.patch("lite.supervisor.os.getpid", return_value=1), \
                mock.patch("lite.supervisor.os.getuid", return_value=65532), \
                mock.patch("lite.supervisor.os.geteuid", return_value=65532), \
                mock.patch("builtins.open", side_effect=open_file), \
                mock.patch("lite.supervisor.subprocess.run", return_value=mock.Mock(stderr=b'openjdk version "21.0.9"')), \
                mock.patch.dict(os.environ, {}, clear=True), \
                mock.patch("lite.supervisor.run_child") as child:
            startup_checks()
            child.assert_not_called()
            child.side_effect = [
                {"status": "succeeded", "output": True},
                {"status": "succeeded", "output": True},
                {"status": "failed", "errorCode": "EXECUTION_FAILED"},
            ]
            startup_checks(deep=True)
            self.assertEqual(child.call_count, 3)

    def test_old_proc_status_falls_back_to_prctl_for_no_new_privs(self):
        status = "CapEff:\t0\nCapPrm:\t0\nCapInh:\t0\nCapBnd:\t0\n"
        def open_file(path, **kwargs):
            import io
            return io.StringIO(status if path == "/proc/self/status" else "25.2.4\njs\npython\n")
        with mock.patch("lite.supervisor.os.getpid", return_value=1), \
                mock.patch("lite.supervisor.os.getuid", return_value=65532), \
                mock.patch("lite.supervisor.os.geteuid", return_value=65532), \
                mock.patch("builtins.open", side_effect=open_file), \
                mock.patch("lite.supervisor.subprocess.run", return_value=mock.Mock(stderr=b'openjdk version "21.0.9"')), \
                mock.patch("lite.supervisor.no_new_privs", return_value=True) as fallback:
            startup_checks()
            fallback.assert_called_once()

    def test_no_new_privs_uses_prctl_when_proc_field_is_missing(self):
        libc = mock.Mock()
        libc.prctl.return_value = 1
        with mock.patch("ctypes.CDLL", return_value=libc):
            self.assertTrue(no_new_privs({}))
            libc.prctl.assert_called_once_with(39, 0, 0, 0, 0)
        libc.prctl.return_value = 0
        with mock.patch("ctypes.CDLL", return_value=libc):
            self.assertFalse(no_new_privs({}))

    def test_network_probe_requires_permission_error_not_refusal(self):
        python_source = runtime_probes(12345)[1][1]
        namespace = {}
        exec(python_source, namespace)
        with mock.patch.dict(os.environ, {}, clear=True):
            def denied(operation):
                if 'ctypes' in operation:
                    raise ModuleNotFoundError(name='_ctypes')
                raise PermissionError('denied')
            with mock.patch("builtins.eval", side_effect=denied), mock.patch.dict(sys.modules, {"ctypes": None}):
                self.assertTrue(namespace["main"](True))
            with mock.patch("builtins.eval", side_effect=ConnectionRefusedError("refused")):
                with self.assertRaises(ConnectionRefusedError):
                    namespace["main"](True)
            with mock.patch("builtins.eval", return_value=None):
                self.assertFalse(namespace["main"](True))

    def test_empty_environment_and_four_fields(self):
        program = "import os,json,sys; x=json.load(sys.stdin); print(json.dumps({'status':'succeeded','output':[sorted(x),dict(os.environ)]}))"
        result = fake_child(program)
        self.assertEqual(result["output"][0], ["input", "language", "source", "timeoutMs"])
        # CPython may insert LC_CTYPE itself; no caller variable crosses Popen.
        self.assertNotIn("PATH", result["output"][1])
        self.assertNotIn("HOME", result["output"][1])

    def test_bounds_on_both_output_streams_and_stdin_not_read(self):
        for fd in (1, 2):
            result = fake_child(f"import os; os.write({fd}, b'x'*200000); import time; time.sleep(5)")
            self.assertEqual(result["errorCode"], "OUTPUT_TOO_LARGE")
        started = time.monotonic()
        result = fake_child("import time; time.sleep(10)", payload={"input": "x" * 60000, "timeoutMs": 100}, budget=.1)
        self.assertEqual(result["errorCode"], "TIMEOUT")
        self.assertLess(time.monotonic() - started, 2)

    def test_cancellation_reaps_before_receipt(self):
        cancel = threading.Event()
        with tempfile.TemporaryDirectory() as directory:
            pidfile = str(Path(directory) / "pid")
            program = f"import os,time; open({pidfile!r},'w').write(str(os.getpid())); time.sleep(20)"
            with concurrent.futures.ThreadPoolExecutor() as pool:
                future = pool.submit(fake_child, program, None, 3, cancel)
                end = time.monotonic() + 2
                while not Path(pidfile).exists() and time.monotonic() < end:
                    threading.Event().wait(.005)
                pid = int(Path(pidfile).read_text())
                cancel.set()
                self.assertEqual(future.result()["status"], "cancelled")
                with self.assertRaises(ProcessLookupError):
                    os.kill(pid, 0)

    def test_exit_race_oom_and_next_child(self):
        for _ in range(15):
            self.assertEqual(fake_child("import json; print(json.dumps({'status':'succeeded','output':1}))")["output"], 1)
        self.assertEqual(fake_child("import os,signal; os.kill(os.getpid(),signal.SIGKILL)")["errorCode"], "RESOURCE_EXHAUSTED")
        self.assertEqual(fake_child("import sys; sys.stderr.write('java.lang.OutOfMemoryError'); sys.exit(1)")["errorCode"], "RESOURCE_EXHAUSTED")
        self.assertEqual(fake_child("print('{\"status\":\"succeeded\",\"output\":2}')")["output"], 2)

    def test_invalid_child_output_and_error_translation(self):
        for output in ('{}', '{"status":"succeeded","output":NaN}', '{"status":"succeeded","status":"succeeded","output":1}'):
            self.assertEqual(fake_child(f"print({output!r})")["errorCode"], "EXECUTION_FAILED")
        self.assertEqual(fake_child("print('{\"status\":\"failed\",\"error\":\"RESPONSE_TOO_LARGE\"}')")["errorCode"], "OUTPUT_TOO_LARGE")

    def test_cancel_after_pipes_close(self):
        cancel = threading.Event()
        with concurrent.futures.ThreadPoolExecutor() as pool:
            future = pool.submit(fake_child, "import os,time; os.close(0); os.close(1); os.close(2); time.sleep(10)", None, 3, cancel)
            threading.Event().wait(.05)
            start = time.monotonic()
            cancel.set()
            self.assertEqual(future.result()["status"], "cancelled")
            self.assertLess(time.monotonic() - start, 1)


class ServiceTests(unittest.TestCase):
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

    def post(self, service, item):
        return service.dispatch("server", "POST", "/internal/v1/code-executions", wire(item))

    def control(self, service, item, method="DELETE", owner="server"):
        return service.dispatch(owner, method, "/internal/v1/code-executions/" + item["requestId"])

    def test_duplicate_conflict_tombstone_and_owner(self):
        calls = []
        def runner(payload, cancel):
            calls.append(payload)
            return {"status": "succeeded", "output": 7}
        service = self.service(runner=runner)
        item = value()
        self.assertEqual(self.post(service, item)[1]["output"], 7)
        self.assertEqual(self.post(service, item)[1]["output"], 7)
        self.assertEqual(len(calls), 1)
        self.assertEqual(self.post(service, dict(item, source="different"))[0], 409)
        self.assertEqual(self.control(service, item, "GET", "other")[0], 403)
        cancelled = value()
        self.assertEqual(self.control(service, cancelled)[1]["status"], "cancelled")
        self.assertEqual(self.post(service, cancelled)[1]["errorCode"], "CANCELLED")
        self.assertEqual(len(calls), 1)

    def test_concurrent_duplicate_cancel_launch_race(self):
        entered = threading.Event()
        calls = []
        def runner(payload, cancel):
            calls.append(payload)
            entered.set()
            cancel.wait(2)
            return {"status": "cancelled"}
        service = self.service(runner=runner)
        item = value()
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            futures = [pool.submit(self.post, service, item) for _ in range(6)]
            self.assertTrue(entered.wait(1))
            self.assertEqual(self.control(service, item)[1]["status"], "cancelled")
            for future in futures:
                self.assertEqual(future.result()[1]["errorCode"], "CANCELLED")
        self.assertEqual(len(calls), 1)

    def test_queue_bound_wait_and_no_late_launch(self):
        release, entered = threading.Event(), threading.Event()
        calls = []
        def runner(payload, cancel):
            calls.append(payload)
            entered.set()
            release.wait(2)
            return {"status": "succeeded", "output": 1}
        service = self.service(concurrency=1, queue_size=1, queue_wait=.1, runner=runner)
        with concurrent.futures.ThreadPoolExecutor() as pool:
            first = pool.submit(self.post, service, value())
            self.assertTrue(entered.wait(1))
            second = pool.submit(self.post, service, value())
            end = time.monotonic() + 1
            while len(service.jobs) != 2 and time.monotonic() < end:
                threading.Event().wait(.001)
            rejected = value()
            rejected_status, rejected_body = self.post(service, rejected)
            self.assertEqual(rejected_status, 429)
            self.assertEqual(rejected_body, {"requestId": rejected["requestId"], "status": "failed", "errorCode": "RATE_LIMITED"})
            self.assertEqual(second.result()[1]["errorCode"], "RATE_LIMITED")
            release.set()
            first.result()
        self.assertEqual(len(calls), 1)

    def test_restart_unknown_no_replay_and_no_guest_data_in_db(self):
        service = self.service(runner=lambda *_: {"status": "succeeded", "output": "private-output"})
        item = value(source="private-source", input="private-input")
        self.post(service, item)
        unknown = value()
        with service.lock:
            service._insert(unknown["requestId"], "digest", "server", "running")
        service.close()
        self.services.remove(service)
        raw = Path(self.path).read_bytes()
        for secret in (b"private-source", b"private-input", b"private-output"):
            self.assertNotIn(secret, raw)
        calls = []
        restarted = self.service(runner=lambda *args: calls.append(args))
        self.assertEqual(self.post(restarted, item)[1]["errorCode"], "CODE_EXECUTION_UNCERTAIN")
        self.assertEqual(self.control(restarted, unknown, "GET")[1]["errorCode"], "CODE_EXECUTION_UNCERTAIN")
        self.assertEqual(self.control(restarted, unknown)[1]["errorCode"], "CODE_EXECUTION_UNCERTAIN")
        self.assertEqual(calls, [])

    def test_capacity_expiry_and_result_cache(self):
        service = self.service(capacity=1, result_ttl=.01,
                               runner=lambda *_: {"status": "succeeded", "output": 1})
        item = value()
        self.post(service, item)
        self.assertEqual(self.post(service, value())[0], 503)
        threading.Event().wait(.02)
        self.assertEqual(self.post(service, item)[1]["errorCode"], "CODE_EXECUTION_UNCERTAIN")
        with service.lock, service.db:
            service.db.execute("UPDATE tasks SET cleaned=?", (time.time() - 86401,))
        self.assertEqual(self.post(service, value())[0], 200)

    def test_cleanup_uncertain_stops_admission(self):
        count = []
        def runner(*_):
            count.append(1)
            if len(count) == 1:
                raise RuntimeError()
            return {"status": "succeeded", "output": 1}
        service = self.service(runner=runner, concurrency=1)
        self.assertEqual(self.post(service, value())[1]["errorCode"], "CODE_EXECUTION_UNCERTAIN")
        self.assertFalse(service.ready)
        self.assertEqual(self.post(service, value())[0], 503)

    def test_real_process_oom_then_fresh_execution(self):
        count = []
        def runner(payload, cancel):
            count.append(1)
            program = ("import os,signal; os.kill(os.getpid(), signal.SIGKILL)" if len(count) == 1
                       else "print('{\"status\":\"succeeded\",\"output\":42}')")
            return run_child(payload, cancel, command=(sys.executable, "-c", program), budget=1)
        service = self.service(runner=runner, concurrency=1)
        self.assertEqual(self.post(service, value())[1]["errorCode"], "RESOURCE_EXHAUSTED")
        self.assertTrue(service.ready)
        self.assertEqual(self.post(service, value())[1]["output"], 42)

    def test_limits_validation(self):
        for concurrency in (0, 17, True):
            with self.assertRaises(ValueError):
                Service(self.path, concurrency=concurrency)
        with self.assertRaises(ApiError):
            request(wire(value(requestId="not-a-uuid")))
        with self.assertRaises(ApiError):
            request(wire(value(timeoutMs=True)))
        with self.assertRaises(ApiError):
            request(b'{"a":1,"a":2}')

    def test_parallel_slots_and_queued_cancel(self):
        barrier = threading.Barrier(3)
        release = threading.Event()
        calls = []
        def runner(payload, cancel):
            calls.append(payload)
            barrier.wait(timeout=2)
            release.wait(2)
            return {"status": "succeeded", "output": payload["input"]}
        service = self.service(runner=runner, concurrency=2)
        with concurrent.futures.ThreadPoolExecutor() as pool:
            a = pool.submit(self.post, service, value(input="first"))
            b = pool.submit(self.post, service, value(input="second"))
            barrier.wait(timeout=2)
            queued = value()
            c = pool.submit(self.post, service, queued)
            end = time.monotonic() + 1
            while len(service.jobs) != 3 and time.monotonic() < end:
                threading.Event().wait(.001)
            self.assertEqual(self.control(service, queued)[1]["status"], "cancelled")
            release.set()
            self.assertEqual(a.result()[1]["output"], "first")
            self.assertEqual(b.result()[1]["output"], "second")
            self.assertEqual(c.result()[1]["errorCode"], "CANCELLED")
        self.assertEqual(len(calls), 2)

    def test_cache_cap_and_token_permissions(self):
        service = self.service(runner=lambda *_: {"status": "succeeded", "output": 1})
        for _ in range(135):
            self.post(service, value())
        self.assertLessEqual(len(service.results), 128)
        path = Path(self.temp.name) / "token"
        path.write_bytes(b"a" * 40 + b"\n")
        path.chmod(0o640)
        self.assertEqual(load_token(str(path)), b"a" * 40)
        path.chmod(0o644)
        with self.assertRaises(ValueError):
            load_token(str(path))

    def test_health_and_http_auth_framing_control_reservation(self):
        release, entered = threading.Event(), threading.Event()
        def runner(payload, cancel):
            entered.set()
            while not release.is_set() and not cancel.wait(.01):
                pass
            return {"status": "succeeded", "output": 1}
        service = self.service(concurrency=1, queue_size=0, runner=runner)
        token = b"a" * 40
        server = Server(("127.0.0.1", 0), service, token, "server")
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        def http(method, path, body=None, auth=True, extra=None):
            client = HTTPConnection(*server.server_address, timeout=4)
            headers = {"Content-Type": "application/json"}
            if auth:
                headers["X-EasyShell-Code-Key"] = token.decode()
            headers.update(extra or {})
            client.request(method, path, body, headers)
            response = client.getresponse()
            result = response.status, json.loads(response.read())
            client.close()
            return result
        item = value()
        try:
            self.assertEqual(http("GET", "/internal/v1/code-health", auth=False)[0], 401)
            self.assertEqual(http("POST", "/internal/v1/code-executions", b"", extra={"Transfer-Encoding": "chunked"})[0], 400)
            with concurrent.futures.ThreadPoolExecutor() as pool:
                post = pool.submit(http, "POST", "/internal/v1/code-executions", wire(item))
                self.assertTrue(entered.wait(1))
                self.assertEqual(http("GET", "/internal/v1/code-health")[1], {"status": "ready", "policyVerified": True})
                self.assertEqual(http("DELETE", "/internal/v1/code-executions/" + item["requestId"])[1]["status"], "cancelled")
                self.assertEqual(post.result()[1]["errorCode"], "CANCELLED")
        finally:
            release.set()
            server.shutdown()
            server.server_close()
            thread.join()

    def test_database_transition_failures_fail_closed(self):
        for broken in ("running", "succeeded", "all"):
            calls = []
            service = self.service(concurrency=1, runner=lambda *args: calls.append(args) or
                                   {"status": "succeeded", "output": "uncommitted"})
            original = service._state
            def state(key, status, cleaned=None):
                if status == broken or broken == "all":
                    raise sqlite3.OperationalError("injected write failure")
                return original(key, status, cleaned)
            with mock.patch.object(service, "_state", side_effect=state):
                item = value()
                status, response = self.post(service, item)
                self.assertEqual(status, 503)
                self.assertEqual(response["requestId"], item["requestId"])
                self.assertEqual(response["errorCode"], "CODE_EXECUTION_UNCERTAIN")
                self.assertFalse(service.ready)
                self.assertEqual(service.jobs, {})
                self.assertTrue(service.workers[0].is_alive())
                self.assertNotIn(item["requestId"], service.results)
                self.assertEqual(len(calls), 0 if broken in ("running", "all") else 1)
            service.close()
            self.services.remove(service)

    def test_strict_envelopes_conflict_queue_cancel_pending(self):
        service = self.service(runner=lambda *_: {"status": "succeeded", "output": 1})
        item = value()
        self.post(service, item)
        status, response = self.post(service, dict(item, source="changed"))
        self.assertEqual(status, 409)
        self.assertEqual(set(response), {"requestId", "status", "errorCode"})
        self.assertEqual(response["requestId"], item["requestId"])
        with service.lock:
            pending = value()
            service._insert(pending["requestId"], None, "server", "cancel_pending")
        status, response = self.control(service, pending, "GET")
        self.assertEqual(status, 503)
        self.assertEqual(response, {"requestId": pending["requestId"], "status": "failed",
                                    "errorCode": "CODE_EXECUTION_UNCERTAIN"})

    def test_utf8_limits_and_surrogates(self):
        for character in ("雪", "😀"):
            item = value(source=character * (32768 // len(character.encode())))
            self.assertEqual(request(wire(item)), item)
            child_result = {"status": "succeeded", "output": character * (65000 // len(character.encode()))}
            result = fake_child("import json,sys; sys.stdout.buffer.write(json.dumps({'status':'succeeded','output':"
                                + ascii(character) + "*" + str(65000 // len(character.encode()))
                                + "},ensure_ascii=False,separators=(',',':')).encode('utf-8'))")
            self.assertEqual(result, child_result)
            self.assertLessEqual(len(wire({"requestId": item["requestId"], **result})), 65536)
        for location in ("source", "input"):
            raw = json.dumps(value(**{location: "\ud800"})).encode()
            with self.assertRaises(ApiError):
                request(raw)
        with self.assertRaises(UnicodeError):
            wire({"output": "\udfff"})
        output = {"status": "succeeded", "output": "雪" * 21820}
        self.assertLess(len(wire(output)), 65536)
        self.assertGreater(len(wire({"requestId": "0" * 36, **output})), 65536)
        self.assertEqual(fake_child("import json,sys; sys.stdout.buffer.write(json.dumps({'status':'succeeded','output':'\\u96ea'*21820},ensure_ascii=False,separators=(',',':')).encode('utf-8'))")["errorCode"], "OUTPUT_TOO_LARGE")


class StartupTests(unittest.TestCase):
    def test_startup_failure_prints_only_error_type(self):
        stderr = io.StringIO()
        secret = "/run/secrets/token-fragment"
        with mock.patch("lite.supervisor.task_heap_mb", side_effect=PermissionError(secret)), \
                redirect_stderr(stderr):
            self.assertEqual(main(), 1)
        self.assertEqual(stderr.getvalue(), "startup failed: PermissionError\n")
        self.assertNotIn(secret, stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
