"""Exercise optional node selection against an isolated upstream business service."""
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from threading import Thread

from verify_access import Client, check, serve, settings


class Upstream(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        if self.path != "/projects/north/tasks/same-id" or self.headers.get("Authorization") != "Bearer local-fixture":
            self.send_error(401)
            return
        state = self.server.upstream
        if isinstance(state, int):
            self.send_response(state)
            self.send_header("Location", "/projects/north/tasks/same-id")
            self.end_headers()
            return
        self.send_response(200)
        self.end_headers()
        self.wfile.write(json.dumps({"data": state}).encode())


def run(root, command, upstream):
    config = settings()
    app = config["applications"][0]
    app.update(lookup=dict(service="FIXTURE", path="/projects/{projectId}/tasks/{requirementId}",
                           projectField="data.project", idField="data.id", nodesField="data.nodes",
                           titleField="data.name", revisionField="data.rev", stateField="data.status",
                           states=["active"], materialField="data.approved"))
    app["routes"][1]["allowMaterial"] = True
    data = dict(project="north", id="same-id", name="Book rooms", rev=7, status="active",
                nodes=["analysis", "design"], approved="approved-body", private="never-share")
    upstream.upstream = data
    os.environ["KUMO_ORIGIN_FIXTURE"] = f"http://127.0.0.1:{upstream.server_port}"
    os.environ["KUMO_UPSTREAM_FIXTURE"] = "local-fixture"
    with serve(command, root, config, "jvm-probe") as port:
        client = Client(port, os.environ["KUMO_CLIENT_NORTH"], "north")
        body = dict(projectId="north", requirementId="same-id")
        with ThreadPoolExecutor(5) as pool:
            ids = list(pool.map(lambda _: client.call("/runs", 202, body, "multi")["runId"], range(5)))
        check(len(set(ids)) == 1)
        a, b = client.wait(ids[0])
        check([a["node"], b["node"]] == data["nodes"] and a["sessionId"] != b["sessionId"])
        check("approved-body" not in a["result"]["output"] and "approved-body" in b["result"]["output"])
        check("never-share" not in str([a, b]) and a["revision"] == "7")
        only, = client.wait(client.submit("specific", "single", "design"))
        check(only["sessionId"] == b["sessionId"] and only["result"]["output"].startswith("designer / 1"))
        upstream.upstream = dict(data, nodes="analysis", rev=8)
        client.submit("wrong", "single", "design", 409)
        resumed, = client.wait(client.call("/runs", 202, body, "return")["runId"])
        check(resumed["sessionId"] == a["sessionId"] and resumed["revision"] == "8")
        for change, status in ((dict(nodes=["analysis", "missing"]), 403), (dict(project="south"), 502),
                               (dict(status="closed"), 409), (dict(nodes=[]), 502), (dict(id="other"), 502),
                               (dict(approved=None), 502), (dict(name="a" * 550000), 502)):
            upstream.upstream = dict(data, **change)
            client.call("/runs", status, body, "invalid")
        for code in (401, 302, 500):
            upstream.upstream = code
            client.call("/runs", 502, body, "invalid")
        check(client.call("/runs", 202, body, "multi")["runId"] == ids[0])
        check(len(list((root / "submissions").glob("*.json"))) == 3)
        print("PASS lookup: scoped URL, optional node, concurrent replay, resume and atomic rejection")


if __name__ == "__main__":
    with ThreadingHTTPServer(("127.0.0.1", 0), Upstream) as upstream, TemporaryDirectory() as temp:
        Thread(target=upstream.serve_forever, daemon=True).start()
        try:
            run(Path(temp), sys.argv[1:], upstream)
        finally:
            upstream.shutdown()
