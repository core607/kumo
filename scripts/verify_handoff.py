"""Replay the local handoff against a built server, using only the public HTTP surface."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from datetime import datetime
from http.client import HTTPConnection
import json
import os
from pathlib import Path
from queue import Empty, Queue
import re
import subprocess
import sys
import tempfile
from threading import Thread
import time
from urllib.parse import urlencode

ROOT = Path(__file__).resolve().parents[1]
REVIEW = "/api/review"


def check(condition, message):
    if not condition:
        raise AssertionError(message)


@contextmanager
def server(command, data, port=0, *, kill=False):
    args = [*command, "--port", str(port), "--data", data]
    with subprocess.Popen(args, cwd=ROOT, stdout=subprocess.PIPE) as process:
        line = Queue()
        Thread(target=lambda: line.put(process.stdout.readline(128)), daemon=True).start()
        try:
            try:
                address = line.get(timeout=15).strip()
            except Empty:
                raise TimeoutError("No listening address within 15 seconds") from None
            match = re.fullmatch(rb"http://127\.0\.0\.1:(\d{1,5})", address)
            check(match, "Expected the loopback address on the first line of stdout")
            yield Demo(int(match[1]), process.pid)
        finally:
            if kill:
                process.kill()
            else:
                process.terminate()
            try:
                process.wait(5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(5)


def exited(pid):
    if os.name == "nt":
        import ctypes
        api = ctypes.WinDLL("kernel32", use_last_error=True)
        api.OpenProcess.restype = ctypes.c_void_p
        handle = ctypes.c_void_p(api.OpenProcess(0x100000, False, pid))  # SYNCHRONIZE
        if not handle:
            return ctypes.get_last_error() == 87  # process no longer exists
        try:
            return api.WaitForSingleObject(handle, 0) == 0
        finally:
            api.CloseHandle(handle)
    try:
        os.kill(pid, 0)
        return False
    except ProcessLookupError:
        return True


def timestamp(value):
    # Python 3.10 needs an explicit offset and at most six fractional digits.
    value = re.sub(r"\.(\d+)", lambda m: "." + m[1][:6].ljust(6, "0"), value)
    return datetime.fromisoformat(value.replace("Z", "+00:00"))


class Demo:
    def __init__(self, port, pid):
        self.port, self.pid = port, pid
        self.case_id = self.request().get("caseId")

    def request(self, path="/api/case", action=None, version=None, expected=200):
        connection = HTTPConnection("127.0.0.1", self.port, timeout=5)
        try:
            if action:
                fields = {"action": action, "version": version}
                if self.case_id is not None:
                    fields["caseId"] = self.case_id
                form = urlencode(fields)
                connection.request("POST", path, form, {"Content-Type": "application/x-www-form-urlencoded"})
            else:
                connection.request("GET", path)
            response = connection.getresponse()
            check(response.status == expected, f"{path} {action}: expected {expected}, got {response.status}")
            body = json.loads(response.read(1 << 20))
            if expected == 409:
                check(body.get("error"), f"{action}: missing conflict reason")
            return body
        finally:
            connection.close()

    def run(self, action, version):
        run_id = self.request("/runs", action, version, 202)["id"]
        deadline = time.monotonic() + 15
        while True:
            run = self.request(f"/runs/{run_id}")
            if run["status"] != "running":
                break
            check(time.monotonic() < deadline, f"{action}: run timed out")
            time.sleep(0.05)
        role = "designer" if action == "design" else "analyst"
        check(run["status"] == "succeeded" and run["output"], f"{action}: no successful result")
        check((run["id"], run["role"], run["action"], run["inputVersion"]) ==
              (run_id, role, action, version), f"{action}: incorrect run identity")
        pid = run["pid"]
        check(pid > 0 and pid != self.pid and exited(pid), f"{action}: expected an exited worker")
        check(timestamp(run["startedAt"]) <= timestamp(run["finishedAt"]), f"{action}: reversed timestamps")
        print(f"{action} {run_id} {role} v{version} pid={pid} exited {run['startedAt']} -> {run['finishedAt']}")
        return run


def verify(command, data):
    with server(command, data) as demo:
        for path, kind in [("/", "text/html"), ("/app.css", "text/css"), ("/app.js", "javascript")]:
            conn = HTTPConnection("127.0.0.1", demo.port, timeout=5)
            try:
                conn.request("GET", path, headers={"Sec-Fetch-Site": "cross-site"})
                res = conn.getresponse()
                name = "index.html" if path == "/" else path[1:]
                built = (ROOT / "web" / "dist" / name).read_bytes()
                check(res.status == 200 and kind in res.getheader("Content-Type", "") and built
                      and res.read(len(built) + 1) == built, f"Missing or stale page asset {path}")
            finally:
                conn.close()
        conn = HTTPConnection("127.0.0.1", demo.port, timeout=5)
        try:
            conn.request("GET", "/api/case", headers={"Sec-Fetch-Site": "cross-site"})
            check(conn.getresponse().status == 403, "Cross-site case access")
        finally:
            conn.close()
        draft = demo.run("draft", 0)
        v1 = demo.request()["drafts"]
        check(len(v1) == 1 and v1[0]["text"] == draft["output"] and "金额" in draft["output"], "Invalid v1")
        answer = demo.run("ask", 1)
        saved = demo.request()
        check(saved["drafts"] == v1 and saved["version"] == 1, "A question modified the draft")
    with server(command, data) as demo:
        check(demo.request() == saved, "Case did not survive restart")
        returned = demo.request(REVIEW, "return", 1)
        check(returned["feedback"] == "去掉金额" and returned["runs"] == [draft, answer], "Invalid return")
        revision = demo.run("revise", 1)
        pending = demo.request()
        v2 = pending["drafts"][1]["text"]
        check(v2 == revision["output"] and "500" in v2 and pending["drafts"][:1] == v1, "Invalid v2")
        demo.request(REVIEW, "approve", 1, 409)
        demo.request("/runs", "design", 2, 409)
        if demo.case_id is not None:
            stale = Demo(demo.port, demo.pid)
            for stale.case_id in (None, "different-case"):
                stale.request(REVIEW, "approve", 2, 409)
                stale.request("/runs", "draft", 0, 409)
        check(demo.request() == pending, "Rejected access changed the case")
        approved = demo.request(REVIEW, "approve", 2)
        check(approved["approved"] == 2 and len(approved["runs"]) == 3, "Approval dispatched a run")
        with ThreadPoolExecutor(4) as pool:
            approvals = list(pool.map(lambda _: demo.request(REVIEW, "approve", 2), range(4)))
        check(approvals == [approved] * 4, "Concurrent approval replay changed the case")
        design = demo.run("design", 2)
        check(design["inputText"] == v2 and not design["instruction"], "Design did not receive exactly v2")
        output = design["output"]
        check(all(term in output for term in ("权限", "500", "501", "缩小")), "Missing export boundaries")
        check(not any(term in v2 + output for term in ("金额", "手机号")), "Excluded field leaked")
        check(demo.request("/runs", "design", 2)["id"] == design["id"], "Duplicate design")
        if demo.case_id is not None:
            stale.request(REVIEW, "approve", 2, 409)
            stale.request("/runs", "design", 2, 409)
        check(demo.request()["runs"] == [draft, answer, revision, design], "Unexpected run history")
    print("PASS: local workers, restart, rejection, approval replay and exact v2 handoff")


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit("Usage: python scripts/verify_handoff.py SERVER [ARG ...]")
    with tempfile.TemporaryDirectory() as folder:
        verify(sys.argv[1:], folder)
