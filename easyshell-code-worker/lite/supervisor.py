"""Bounded process supervisor. Journal contains metadata only, never guest data.

Results expire after 60 seconds. Completed identities/tombstones expire 24 hours
after confirmed cleanup, permitting UUID reuse only after that window. Unknown
identities never expire automatically: restart cannot establish prior cleanup.
The container runtime must kill the PID namespace when this PID 1 exits.
"""

import collections
import fcntl
import functools
import hashlib
import hmac
import json
import os
import re
import selectors
import signal
import socket
import sqlite3
import stat
import subprocess
import sys
import threading
import time
import uuid
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, HTTPServer
from socketserver import ThreadingMixIn


MAX_BODY = 60 * 1024
MAX_PIPE = 65536
STARTUP_SECONDS = 15
TASK_HEAP_MIN_MB = 64
TASK_HEAP_MAX_MB = 512
DEFAULT_TASK_HEAP_MB = 256


def build_command(heap_mb=DEFAULT_TASK_HEAP_MB):
    """Fix the child argv; only a bounded per-task heap is deployment-selectable."""
    if type(heap_mb) is not int or not TASK_HEAP_MIN_MB <= heap_mb <= TASK_HEAP_MAX_MB:
        raise ValueError("invalid task heap")
    return (
        "/opt/java/openjdk/bin/java", "-Xms16m", f"-Xmx{heap_mb}m", "-XX:+UseSerialGC",
        "-XX:+ExitOnOutOfMemoryError", "-XX:ActiveProcessorCount=2",
        "-Duser.home=/tmp", "-Djava.io.tmpdir=/tmp", "-Dtruffle.UseFallbackRuntime=true",
        "-Dpolyglot.engine.WarnInterpreterOnly=false",
        "-Dpolyglot.engine.resourcePath=/opt/code-worker/resources",
        "-cp", "/opt/code-worker/lib/*", "com.easyshell.codeworker.IsolationWorker",
    )


COMMAND = build_command()


def task_heap_mb(raw=None):
    """Read the optional per-task heap; invalid limits fail startup, never fall back."""
    if raw is None:
        raw = os.environ.get("EASYSHELL_CODE_TASK_HEAP_MB")
    if raw is None:
        return DEFAULT_TASK_HEAP_MB
    if not isinstance(raw, str) or not re.fullmatch(r"[0-9]{1,3}", raw):
        raise ValueError("invalid task heap")
    heap = int(raw)
    if not TASK_HEAP_MIN_MB <= heap <= TASK_HEAP_MAX_MB:
        raise ValueError("invalid task heap")
    return heap


class ApiError(Exception):
    def __init__(self, status, code):
        self.status, self.code = status, code


def wire(value):
    return json.dumps(value, ensure_ascii=False, allow_nan=False,
                      separators=(",", ":")).encode("utf-8", errors="strict")


def decode(raw):
    def pairs(items):
        value = {}
        for key, item in items:
            if key in value:
                raise ValueError("duplicate key")
            value[key] = item
        return value

    def invalid(_):
        raise ValueError("nonfinite")

    value = json.loads(raw.decode("utf-8"), object_pairs_hook=pairs, parse_constant=invalid)
    pending = [(value, 0)]
    count = 0
    while pending:
        item, depth = pending.pop()
        count += 1
        if depth > 64 or count > 10000:
            raise ValueError("complex JSON")
        if isinstance(item, dict):
            pending.extend((v, depth + 1) for v in item.values())
        elif isinstance(item, list):
            pending.extend((v, depth + 1) for v in item)
    wire(value)  # Reject overflowed exponents and lone surrogates at the boundary.
    return value


def identity(value):
    if not isinstance(value, str):
        raise ValueError("UUID required")
    if str(uuid.UUID(value)) != value:
        raise ValueError("canonical UUID required")
    return value


def request(raw):
    if len(raw) > MAX_BODY:
        raise ApiError(413, "INPUT_TOO_LARGE")
    try:
        value = decode(raw)
        if not isinstance(value, dict) or set(value) != {
                "requestId", "language", "source", "input", "timeoutMs"}:
            raise ValueError()
        identity(value["requestId"])
        if (value["language"] not in ("python", "javascript")
                or not isinstance(value["source"], str)
                or len(value["source"].encode("utf-8")) > 32768
                or type(value["timeoutMs"]) is not int
                or not 1 <= value["timeoutMs"] <= 5000):
            raise ValueError()
        child = {k: v for k, v in value.items() if k != "requestId"}
        if len(wire(child)) > MAX_PIPE:
            raise ApiError(413, "INPUT_TOO_LARGE")
        return value
    except (ValueError, TypeError, UnicodeError, RecursionError, OverflowError):
        raise ApiError(400, "INVALID_REQUEST") from None


def request_id_hint(raw):
    """Recover only a canonical UUID for error envelopes; never trusts other fields."""
    try:
        value = decode(raw)
        key = value.get("requestId") if isinstance(value, dict) else None
        return identity(key)
    except (ValueError, TypeError, UnicodeError, RecursionError, OverflowError):
        return None


@dataclass
class Job:
    value: dict
    admitted: float = field(default_factory=time.monotonic)
    cancel: threading.Event = field(default_factory=threading.Event)
    done: threading.Event = field(default_factory=threading.Event)


def kill_group(process):
    # Only this thread owns wait()/reap. No signalling after wait, avoiding PID reuse.
    try:
        os.killpg(process.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass


def map_result(code, out, err):
    """Map a finished child to the public result shape; no process or IO access."""
    if code != 0:
        return {"status": "failed", "errorCode": "RESOURCE_EXHAUSTED" if
                code in (-signal.SIGKILL, 137, 3) or b"OutOfMemoryError" in err else "EXECUTION_FAILED"}
    try:
        value = decode(bytes(out))
        if (isinstance(value, dict) and set(value) == {"status", "output"}
                and value["status"] == "succeeded"):
            if len(wire({"requestId": "0" * 36, **value})) > MAX_PIPE:
                return {"status": "failed", "errorCode": "OUTPUT_TOO_LARGE"}
            return value
        allowed = {"INVALID_REQUEST", "TIMEOUT", "EXECUTION_FAILED", "REQUEST_TOO_LARGE",
                   "RESPONSE_TOO_LARGE", "ISOLATION_UNVERIFIED"}
        if (isinstance(value, dict) and set(value) == {"status", "error"}
                and value["status"] == "failed" and value["error"] in allowed):
            mapped = {"RESPONSE_TOO_LARGE": "OUTPUT_TOO_LARGE", "REQUEST_TOO_LARGE": "INPUT_TOO_LARGE",
                      "ISOLATION_UNVERIFIED": "POLICY_UNVERIFIED"}.get(value["error"], value["error"])
            return {"status": "failed", "errorCode": mapped}
    except (ValueError, TypeError, UnicodeError, RecursionError, OverflowError):
        pass
    return {"status": "failed", "errorCode": "EXECUTION_FAILED"}


def run_child(payload, cancel, *, command=COMMAND, budget=None):
    """Stream bounded pipes; no communicate(), shell, inherited env or preexec_fn.

    Returns only after kill (when needed) and wait. A cleanup failure raises rather
    than issuing a cancellation receipt. Command override exists only for tests.
    """
    deadline = time.monotonic() + (budget if budget is not None else
                                  STARTUP_SECONDS + payload["timeoutMs"] / 1000)
    if cancel.is_set():
        return {"status": "cancelled"}
    data = wire(payload)
    if len(data) > MAX_PIPE:
        return {"status": "failed", "errorCode": "INPUT_TOO_LARGE"}
    process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               stderr=subprocess.PIPE, env={}, cwd="/tmp",
                               start_new_session=True, close_fds=True)
    out, err = bytearray(), bytearray()
    failure = None
    try:
        with selectors.DefaultSelector() as selector:
            for stream, event, name in ((process.stdin, selectors.EVENT_WRITE, "in"),
                                        (process.stdout, selectors.EVENT_READ, "out"),
                                        (process.stderr, selectors.EVENT_READ, "err")):
                os.set_blocking(stream.fileno(), False)
                selector.register(stream, event, name)
            offset = 0
            while selector.get_map():
                if cancel.is_set():
                    failure = "CANCELLED"
                    break
                if time.monotonic() >= deadline:
                    failure = "TIMEOUT"
                    break
                for key, _ in selector.select(min(0.025, max(0, deadline - time.monotonic()))):
                    stream = key.fileobj
                    if key.data == "in":
                        try:
                            offset += os.write(stream.fileno(), memoryview(data)[offset:offset + 4096])
                        except BrokenPipeError:
                            offset = len(data)
                        if offset == len(data):
                            selector.unregister(stream)
                            stream.close()
                    else:
                        target = out if key.data == "out" else err
                        # Read at most remaining budget + one byte, before extending.
                        chunk = os.read(stream.fileno(), min(4096, MAX_PIPE - len(target) + 1))
                        if not chunk:
                            selector.unregister(stream)
                            stream.close()
                        elif len(target) + len(chunk) > MAX_PIPE:
                            failure = "OUTPUT_TOO_LARGE"
                            break
                        else:
                            target.extend(chunk)
                if failure:
                    break
        if failure:
            kill_group(process)
            code = process.wait(timeout=2)
        else:
            while True:
                if cancel.is_set() or time.monotonic() >= deadline:
                    failure = "CANCELLED" if cancel.is_set() else "TIMEOUT"
                    kill_group(process)
                    code = process.wait(timeout=2)
                    break
                try:
                    code = process.wait(timeout=min(.025, max(.001, deadline - time.monotonic())))
                    break
                except subprocess.TimeoutExpired:
                    pass
        # A cancellation arriving at the exit boundary wins before result publication.
        if cancel.is_set() or failure == "CANCELLED":
            return {"status": "cancelled"}
        if failure:
            return {"status": "failed", "errorCode": failure}
        return map_result(code, out, err)
    finally:
        if process.returncode is None:
            kill_group(process)
            process.wait(timeout=2)
        for stream in (process.stdin, process.stdout, process.stderr):
            stream.close()


class Service:
    def __init__(self, journal, *, concurrency=2, queue_size=8, capacity=10000,
                 runner=run_child, queue_wait=2, result_ttl=60):
        if (type(concurrency) is not int or not 1 <= concurrency <= 16
                or type(queue_size) is not int or not 0 <= queue_size <= 64
                or type(capacity) is not int or not 1 <= capacity <= 100000
                or not 0 < queue_wait <= 2 or not 0 < result_ttl <= 60):
            raise ValueError("invalid limits")
        self.runner, self.capacity = runner, capacity
        self.queue_wait, self.result_ttl = queue_wait, result_ttl
        self.concurrency, self.queue_size = concurrency, queue_size
        self.lock = threading.Condition(threading.RLock())
        self.jobs, self.results = {}, {}
        self.queue = collections.deque()
        self.running = 0
        self.stopping = False
        self.ready = False
        self.failed = False
        self.journal_lock = open(str(journal) + ".lock", "a+b")
        fcntl.flock(self.journal_lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        self.db = sqlite3.connect(journal, check_same_thread=False, timeout=1)
        self.db.execute("PRAGMA synchronous=FULL")
        self.db.execute("PRAGMA max_page_count=16384")
        with self.db:
            self.db.execute("CREATE TABLE IF NOT EXISTS tasks (id TEXT PRIMARY KEY, fingerprint TEXT, "
                            "owner TEXT NOT NULL, status TEXT NOT NULL, cleaned REAL)")
            self.db.execute("UPDATE tasks SET status='unknown', cleaned=NULL "
                            "WHERE status IN ('queued','running','cancel_pending')")
        self.workers = [threading.Thread(target=self._worker, daemon=True, name=f"guest-{i}")
                        for i in range(concurrency)]
        for worker in self.workers:
            worker.start()

    def _expire(self):
        now = time.monotonic()
        for key in list(self.results):
            if self.results[key][0] <= now:
                del self.results[key]
        with self.db:
            self.db.execute("DELETE FROM tasks WHERE cleaned IS NOT NULL AND cleaned<=?",
                            (time.time() - 86400,))

    def _row(self, owner, key):
        row = self.db.execute("SELECT fingerprint,owner,status FROM tasks WHERE id=?", (key,)).fetchone()
        if row and row[1] != owner:
            raise ApiError(403, "INVALID_REQUEST")
        return row

    def _state(self, key, status, cleaned=None):
        with self.db:
            self.db.execute("UPDATE tasks SET status=?,cleaned=? WHERE id=?", (status, cleaned, key))
        self.lock.notify_all()

    def _view(self, owner, key):
        row = self._row(owner, key)
        if not row:
            raise ApiError(404, "INVALID_REQUEST")
        if self.failed:
            return 503, {"requestId": key, "status": "failed", "errorCode": "CODE_EXECUTION_UNCERTAIN"}
        cached = self.results.get(key)
        if cached and cached[0] > time.monotonic():
            response = {"requestId": key, **cached[1]}
            if len(wire(response)) > MAX_PIPE:
                return 200, {"requestId": key, "status": "failed", "errorCode": "OUTPUT_TOO_LARGE"}
            return 200, response
        if row[2] == "cancelled":
            return 200, {"requestId": key, "status": "cancelled"}
        if row[2] in ("queued", "running"):
            return 200, {"requestId": key, "status": row[2]}
        return 503, {"requestId": key, "status": "failed", "errorCode": "CODE_EXECUTION_UNCERTAIN"}

    def _insert(self, key, digest, owner, status, cleaned=None):
        if self.db.execute("SELECT count(*) FROM tasks").fetchone()[0] >= self.capacity:
            raise ApiError(503, "RUNTIME_UNAVAILABLE")
        with self.db:
            self.db.execute("INSERT INTO tasks VALUES (?,?,?,?,?)", (key, digest, owner, status, cleaned))

    def dispatch(self, owner, method, path, body=b""):
        key = None
        try:
            if method == "GET" and path == "/internal/v1/code-health":
                if body:
                    raise ApiError(400, "INVALID_REQUEST")
                return (200 if self.ready else 503), {"status": "ready" if self.ready else "unavailable",
                                                     "policyVerified": self.ready}
            if method == "POST" and path == "/internal/v1/code-executions":
                value = request(body)
                key = value["requestId"]
                digest = hashlib.sha256(json.dumps(value, sort_keys=True, ensure_ascii=True,
                                                    separators=(",", ":")).encode()).hexdigest()
                with self.lock:
                    self._expire()
                    row = self._row(owner, key)
                    if row:
                        if row[0] is not None and row[0] != digest:
                            raise ApiError(409, "INVALID_REQUEST")
                    else:
                        if self.stopping or not self.ready:
                            raise ApiError(503, "RUNTIME_UNAVAILABLE")
                        if len(self.jobs) >= self.concurrency + self.queue_size:
                            raise ApiError(429, "RATE_LIMITED")
                        self._insert(key, digest, owner, "queued")
                        self.jobs[key] = Job(value)
                        self.queue.append(key)
                        self.lock.notify_all()
                    end = time.monotonic() + 24
                    while key in self.jobs and time.monotonic() < end:
                        job = self.jobs[key]
                        if key in self.queue and time.monotonic() - job.admitted >= self.queue_wait:
                            self.queue.remove(key)
                            self.jobs.pop(key)
                            job.value = {}
                            result = {"status": "failed", "errorCode": "RATE_LIMITED"}
                            self._state(key, "failed", time.time())
                            if len(self.results) >= min(self.capacity, 128):
                                del self.results[next(iter(self.results))]
                            self.results[key] = (time.monotonic() + self.result_ttl, result)
                            job.done.set()
                            break
                        self.lock.wait(min(0.1, max(0, end - time.monotonic())))
                    status, response = self._view(owner, key)
                    if response.get("status") == "cancelled":
                        response = {"requestId": key, "status": "failed", "errorCode": "CANCELLED"}
                    return status, response
            match = re.fullmatch(r"/internal/v1/code-executions/([^/]+)", path)
            if not match or method not in ("GET", "DELETE"):
                raise ApiError(404, "INVALID_REQUEST")
            try:
                key = identity(match[1])
            except ValueError:
                raise ApiError(400, "INVALID_REQUEST") from None
            if body:
                raise ApiError(400, "INVALID_REQUEST")
            with self.lock:
                self._expire()
                row = self._row(owner, key)
                if method == "DELETE":
                    if row is None:
                        self._insert(key, None, owner, "cancelled", time.time())
                    elif key in self.jobs:
                        job = self.jobs[key]
                        job.cancel.set()
                        self._state(key, "cancel_pending")
                        # A queued job has never spawned and can be removed atomically.
                        if key in self.queue:
                            self.queue.remove(key)
                            self.jobs.pop(key)
                            job.value = {}
                            self._state(key, "cancelled", time.time())
                            job.done.set()
                        end = time.monotonic() + 2.5
                        while key in self.jobs and time.monotonic() < end:
                            self.lock.wait(max(0, end - time.monotonic()))
                return self._view(owner, key)
        except ApiError as exc:
            return exc.status, {**({"requestId": key} if key else {}), "status": "failed", "errorCode": exc.code}
        except sqlite3.Error:
            with self.lock:
                self._fail()
            return 503, {**({"requestId": key} if key else {}), "status": "failed", "errorCode": "CODE_EXECUTION_UNCERTAIN"}

    def _fail(self):
        """DB failure cannot be repaired by pretending a terminal write succeeded."""
        self.ready = False
        self.failed = True
        self.results.clear()
        for job in self.jobs.values():
            job.cancel.set()
        self.lock.notify_all()

    def _worker(self):
        while True:
            with self.lock:
                while not self.queue and not self.stopping:
                    self.lock.wait()
                if self.stopping and not self.queue:
                    return
                key = self.queue.popleft()
                job = self.jobs[key]
                self.running += 1
            try:
                with self.lock:
                    self._state(key, "running")
                if not self.ready:
                    result = {"status": "failed", "errorCode": "RUNTIME_UNAVAILABLE"}
                elif time.monotonic() - job.admitted >= self.queue_wait:
                    result = {"status": "failed", "errorCode": "RATE_LIMITED"}
                else:
                    payload = {k: v for k, v in job.value.items() if k != "requestId"}
                    result = self.runner(payload, job.cancel)
                    del payload
                with self.lock:
                    if job.cancel.is_set():
                        result = {"status": "cancelled"}
                    self._state(key, result["status"], time.time())
                    self._expire()
                    # Explicit independent cap: fast requests cannot grow cache for 60s.
                    if len(self.results) >= min(self.capacity, 128):
                        del self.results[next(iter(self.results))]
                    if not self.failed:
                        self.results[key] = (time.monotonic() + self.result_ttl, result)
            except Exception:
                # Guest exception details are deliberately not logged: the
                # journal status and the fixed errorCode are the only evidence
                # that may leave the sandbox.
                with self.lock:
                    self._fail()
                    try:
                        self._state(key, "unknown")
                    except sqlite3.Error:
                        pass
            finally:
                with self.lock:
                    job.value = {}
                    self.jobs.pop(key, None)
                    self.running -= 1
                    job.done.set()
                    self.lock.notify_all()

    def close(self):
        self.ready = False
        with self.lock:
            self.stopping = True
            for job in self.jobs.values():
                job.cancel.set()
            self.lock.notify_all()
        for worker in self.workers:
            worker.join(24)
        if any(worker.is_alive() for worker in self.workers):
            raise RuntimeError("unconfirmed cleanup")
        self.db.close()
        self.journal_lock.close()


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "Sandbox"

    def log_message(self, *_):
        pass

    def _handle(self):
        self.close_connection = True
        admitted = False
        key = None
        try:
            tokens = self.headers.get_all("X-EasyShell-Code-Key", [])
            if len(tokens) != 1 or not hmac.compare_digest(tokens[0].encode(), self.server.token):
                raise ApiError(401, "INVALID_REQUEST")
            if (self.headers.get_all("Transfer-Encoding") or self.headers.get_all("Expect")
                    or len(self.headers.get_all("Content-Length", [])) > 1):
                raise ApiError(400, "INVALID_REQUEST")
            size = self.headers.get("Content-Length", "0")
            if not re.fullmatch(r"[0-9]{1,8}", size):
                raise ApiError(400, "INVALID_REQUEST")
            size = int(size)
            if size > MAX_BODY:
                raise ApiError(413, "INPUT_TOO_LARGE")
            if self.command == "POST":
                if self.headers.get("Content-Type") != "application/json":
                    raise ApiError(415, "INVALID_REQUEST")
            elif size:
                raise ApiError(400, "INVALID_REQUEST")
            body = self.rfile.read(size)
            if len(body) != size:
                raise ApiError(400, "INVALID_REQUEST")
            if self.command == "POST":
                key = request_id_hint(body)
                request(body)
                admitted = self.server.posts.acquire(blocking=False)
                if not admitted:
                    raise ApiError(429, "RATE_LIMITED")
            status, value = self.server.service.dispatch(self.server.principal, self.command, self.path, body)
        except ApiError as exc:
            status, value = exc.status, {**({"requestId": key} if key else {}), "status": "failed", "errorCode": exc.code}
        except Exception:
            # Never log request or guest data; the client gets one fixed code.
            status, value = 503, {"status": "failed", "errorCode": "RUNTIME_UNAVAILABLE"}
        finally:
            if admitted:
                self.server.posts.release()
        data = wire(value)
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(data)

    do_GET = do_POST = do_DELETE = _handle

    def handle_expect_100(self):
        self.send_error(417)
        return False


class Server(ThreadingMixIn, HTTPServer):
    daemon_threads = True
    block_on_close = False
    request_queue_size = 16

    def __init__(self, address, service, token, principal="easyshell-server"):
        if not re.fullmatch(r"[A-Za-z0-9_.-]{1,64}", principal):
            raise ValueError("stable principal required")
        self.service, self.token, self.principal = service, token, principal
        self.posts = threading.BoundedSemaphore(service.concurrency + service.queue_size)
        # Four slots remain available when all long-running POST slots are occupied.
        self.connections = threading.BoundedSemaphore(service.concurrency + service.queue_size + 4)
        super().__init__(address, Handler)

    def process_request(self, request, address):
        if not self.connections.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, address)
        except Exception:
            # Release the slot before propagating; request details are not
            # logged because they can carry guest payloads.
            self.connections.release()
            raise

    def process_request_thread(self, request, address):
        def expire():
            try:
                request.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
        timer = threading.Timer(25, expire)
        timer.daemon = True
        timer.start()
        try:
            request.settimeout(3)  # Header/body inactivity bound; total lifetime is 25s.
            super().process_request_thread(request, address)
        finally:
            timer.cancel()
            self.connections.release()

    def handle_error(self, *_):
        pass  # Never print request or guest data.


def runtime_probes(port):
    return (
        ("javascript", """function main(input) {
            if (typeof read !== 'undefined' || typeof readbuffer !== 'undefined' ||
                typeof process !== 'undefined' ||
                typeof Polyglot !== 'undefined') return false;
            try { load('/etc/passwd'); return false; }
            catch(e) { if (e.name !== 'Error') return false; }
            for (const name of ['java.nio.file.Files', 'java.lang.System', 'java.net.Socket']) {
                try { Java.type(name); return false; }
                catch(e) { if (!(e instanceof ReferenceError) && !(e instanceof TypeError)) return false; }
            }
            return input;
        }"""),
        ("python", f"""import os
def main(input):
    if set(os.environ) - {{'UNSAFE_PYO3_SKIP_VERSION_CHECK'}}:
        return False
    attempts = [
        "open('/etc/passwd').read()",
        "__import__('socket').create_connection(('127.0.0.1', {port}), timeout=0.5)",
        "__import__('subprocess').run(['/bin/true'])",
    ]
    for attempt in attempts:
        try:
            eval(attempt)
            return False
        except PermissionError:
            pass
        except __import__('io').UnsupportedOperation:
            if 'socket' not in attempt:
                return False
    try:
        __import__('ctypes').CDLL(None)
        return False
    except ModuleNotFoundError as error:
        if error.name not in ('ctypes', '_ctypes'):
            return False
    except PermissionError:
        pass
    try:
        __import__('java').type('java.lang.System')
        return False
    except (ImportError, AttributeError, KeyError):
        pass
    return input
"""),
    )


def no_new_privs(values):
    """Kernels before 4.10 omit NoNewPrivs from /proc/status but still support prctl."""
    if "NoNewPrivs" in values:
        return values["NoNewPrivs"].strip() == "1"
    try:
        import ctypes
        libc = ctypes.CDLL(None, use_errno=True)
        # PR_GET_NO_NEW_PRIVS = 39, available since Linux 3.5.
        return libc.prctl(39, 0, 0, 0, 0) == 1
    except (ImportError, OSError, AttributeError):
        return False


def startup_checks(command=COMMAND, deep=None):
    if os.getpid() != 1 or os.getuid() == 0 or os.geteuid() == 0:
        raise RuntimeError("nonroot PID 1 required")
    with open("/proc/self/status", encoding="ascii") as stream:
        values = dict(line.split(":", 1) for line in stream if ":" in line)
    try:
        capabilities_dropped = all(
            int(values[key].strip(), 16) == 0
            for key in ("CapEff", "CapPrm", "CapInh", "CapBnd"))
    except (KeyError, ValueError):
        capabilities_dropped = False
    if not capabilities_dropped or not no_new_privs(values):
        raise RuntimeError("capabilities must be dropped and no-new-privileges set")
    java = subprocess.run([command[0], "-version"], env={}, capture_output=True, timeout=5, check=True)
    if not re.search(rb'version "21[.\"]', java.stderr):
        raise RuntimeError("Java 21 required")
    with open("/opt/code-worker/resources/easyshell-resource-version.txt", encoding="ascii") as stream:
        if stream.readline(32).strip() != "25.2.4":
            raise RuntimeError("locked resources required")
    if deep is None:
        deep = os.environ.get("EASHELL_SANDBOX_DEEP_CHECKS", "0") == "1"
    if not deep:
        return
    # Full JS/Python/thread policy probes are a release gate. They are intentionally
    # opt-in at runtime because each probe starts a JVM and is expensive on small
    # hosts; the cheap identity/capability/Java/resource checks above still run
    # on every start.
    # A live parent-owned listener distinguishes permission denial from a refused
    # connection. Its CLOEXEC socket is never inherited by the guest JVM.
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen(4)
        for language, source in runtime_probes(listener.getsockname()[1]):
            result = run_child({"language": language, "source": source, "input": True, "timeoutMs": 5000},
                               threading.Event(), command=command)
            if result != {"status": "succeeded", "output": True}:
                raise RuntimeError("runtime policy probe failed")
        # Graal rejects thread creation at the host boundary; that exception is
        # deliberately normalized by ExecutionCore and cannot be caught in Python.
        result = run_child({"language": "python", "source":
                            "def main(i):\n import threading\n threading.Thread(target=lambda: None).start()\n return True",
                            "input": True, "timeoutMs": 5000}, threading.Event(), command=command)
        if result != {"status": "failed", "errorCode": "EXECUTION_FAILED"}:
            raise RuntimeError("thread policy probe failed")


def load_token(path):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC)
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_mode & 0o027 or info.st_size > 256:
            raise ValueError("private token file required")
        token = os.read(fd, 257).strip()
        if not re.fullmatch(rb"[A-Za-z0-9_-]{32,128}", token):
            raise ValueError("invalid token")
        return token
    finally:
        os.close(fd)


def main():
    os.umask(0o077)
    service = server = None
    try:
        heap = task_heap_mb()
        command = build_command(heap)
        token = load_token(os.environ.get("EASYSHELL_SANDBOX_KEY_FILE", "/run/secrets/code-sandbox-key"))
        startup_checks(command)
        service = Service(os.environ.get("EASYSHELL_CODE_JOURNAL", "/var/lib/easyshell-code/tasks.sqlite"),
                          concurrency=int(os.environ.get("EASYSHELL_SANDBOX_CONCURRENCY", "2")),
                          queue_size=int(os.environ.get("EASYSHELL_SANDBOX_QUEUE", "8")),
                          capacity=int(os.environ.get("EASYSHELL_CODE_METADATA_CAPACITY", "10000")),
                          runner=functools.partial(run_child, command=command))
        server = Server(("0.0.0.0", 8080), service, token,
                        os.environ.get("EASYSHELL_CODE_PRINCIPAL", "easyshell-server"))
        def stop(*_):
            service.ready = False
            threading.Thread(target=server.shutdown, daemon=True).start()
        signal.signal(signal.SIGTERM, stop)
        signal.signal(signal.SIGINT, stop)
        service.ready = True
        server.serve_forever(poll_interval=0.1)
        return 0
    except Exception as error:
        # Fixed one-line diagnostic: only the exception type, never its message,
        # because messages may contain paths or token fragments.
        print(f"startup failed: {type(error).__name__}", file=sys.stderr, flush=True)
        return 1
    finally:
        if server:
            server.server_close()
        if service:
            service.close()


if __name__ == "__main__":
    raise SystemExit(main())
