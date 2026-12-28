"""Exercise the two caller endpoints, scoped admission and engine catalog against the real server."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from threading import Thread
import time
from unittest.mock import patch

from http.client import HTTPConnection
from admin_http import ROOT, post, get, check, server


def api(demo, credential, data=None, run="", key="replay", expected=200):
    conn = HTTPConnection("127.0.0.1", demo.port, timeout=5)
    try:
        headers = {"Authorization": "Bearer " + credential, "Content-Type": "application/json",
                   "Idempotency-Key": key}
        path = "/api/access/runs" + ("/" + run if run else "")
        conn.request("GET" if run else "POST", path, json.dumps(data) if data else None, headers)
        response = conn.getresponse()
        check(response.status == expected, f"Expected {expected}, received {response.status}")
        return json.loads(response.read())
    finally:
        conn.close()


class Caller(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        check(not self.headers.get("Authorization"), "Application key leaked to upstream")
        if self.path == "/directory":
            self.server.reads += 1
            data = dict(projects=[dict(projectId="alpha", projectName="业务中心",
                                       nodes=[dict(id=n, name="节点 " + n) for n in ["a", "b"]])])
        else:
            _, project, key = self.path.split("/")
            data = dict(projectId=project, requirementId=key, title="订单查询", nodes=["a", "b"], content="授权内容")
        response = json.dumps(data).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(response)))
        self.end_headers()
        self.wfile.write(response)


def setup(demo, url):
    result = post(demo, "/systems", dict(action="save", id="", version=0, name="外部工作台", code="tests",
                  description="", directoryUrl=url + "/directory", detailUrl=url + "/{projectId}/{requirementId}", enabled=True))
    app, token = result["system"]["id"], result["apiKey"]
    check(token and token not in str(get(demo, ROOT + "/systems")), "Key echoed by listing")
    engine = post(demo, "/engines", dict(id="", version=0, name="独立引擎", image="example/custom:1", enabled=True))
    created = post(demo, "/agents", dict(id="", name="校对", prompt="检查文本", version=0,
                                         engine=engine["id"], enabled=True))
    check(created["id"] and created["engine"] == engine["id"], "Missing generated Agent identity or engine")
    post(demo, "/engines/delete", dict(id=engine["id"], version=1), 409)
    post(demo, "/systems/directory", dict(appId=app))
    binding = dict(action="create", appId=app, version=1, projectId="alpha", node="a",
                   agentId="analyst", environmentId="default")
    post(demo, "/bindings", binding, 409)
    env, = get(demo, ROOT + "/execution-environments")["environments"]
    env.pop("testing")
    env.pop("used")
    post(demo, "/execution-environments", dict(env, allocations={"sample": 2, app: 1}), 400)
    post(demo, "/execution-environments", dict(env, allocations={"sample": 1, app: 1}))
    post(demo, "/bindings", dict(binding, agentId=created["id"]), 409)
    post(demo, "/bindings", binding)
    post(demo, "/bindings", dict(binding, version=2), 409)
    post(demo, "/bindings", dict(binding, version=2, node="b", agentId="designer"))
    post(demo, "/agents/delete", dict(id=created["id"], version=1))
    post(demo, "/engines/delete", dict(id=engine["id"], version=1))
    return app, token


def complete(demo, token, batch):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        steps = api(demo, token, run=batch)
        if all(s["result"] for s in steps):
            check(all(s["status"] == "succeeded" and "授权内容" in s["result"]["output"] for s in steps),
                  "Missing worker output or material")
            return steps
        time.sleep(.05)
    raise TimeoutError("No result from managed application")


def verify(command, root, caller):
    with server(command, root) as demo:
        app, token = setup(demo, f"http://127.0.0.1:{caller.server_port}")
        check(caller.reads == 1, "Directory should only be fetched once per selection")
        req = dict(projectId="alpha", requirementId="work-1", instruction="校对")
        batch = api(demo, token, req, expected=202)["runId"]
        check(api(demo, token, req, expected=202)["runId"] == batch, "Replay resubmitted work")
        api(demo, token, dict(req, node="b"), key="busy", expected=409)
        progress = api(demo, token, run=batch)
        check(len(progress) == 2 and any(s["status"] == "queued" for s in progress),
              "Missing parallel nodes or the fixed allocation was exceeded")
        steps = complete(demo, token, batch)
        check(len({s["sessionId"] for s in steps}) == 2, "Node sessions overlapped")
        rows = get(demo, ROOT)["runs"]
        check(len(rows) == 2 and all(r["projectName"] == "业务中心" and r["nodeName"] == "节点 " + r["node"]
              and r["businessTitle"] == "订单查询" and r["engineId"] == "builtin" for r in rows), "Bad task snapshot")
        issued = post(demo, "/systems", dict(action="rotate", id=app, version=3))
        api(demo, token, run=batch, expected=401)
        fresh = issued["apiKey"]
        check(fresh != token, "Key rotation failed")
    with server(command, root) as demo:
        follow = api(demo, fresh, dict(req, node="b", instruction="补充"), key="next", expected=202)["runId"]
        step, = complete(demo, fresh, follow)
        check("历史 1 轮" in step["result"]["output"], "Lost node history during restart")
        post(demo, "/systems", dict(action="revoke", id=app, version=4))
        api(demo, fresh, run=follow, expected=401)
    for path in root.rglob("*"):
        if path.is_file():
            data = path.read_bytes()
            check(not any(key.encode() in data for key in (token, fresh)), "Plaintext application key on disk")
    print("PASS: generated API key, one directory read, two-node fanout, fixed quota, pinned placement, rotation and restart")


if __name__ == "__main__":
    with TemporaryDirectory() as folder, ThreadingHTTPServer(("127.0.0.1", 0), Caller) as caller:
        caller.reads = 0
        Thread(target=caller.serve_forever, daemon=True).start()
        try:
            with patch.dict(os.environ, KUMO_MOCK="1", KUMO_MAX_JOBS="2"):
                verify([*sys.argv[1:], "--provider", "python-probe", "--python", sys.executable], Path(folder), caller)
        finally:
            caller.shutdown()
