"""Real Linux SDK + bundled CLI, with no external network or credentials."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from threading import Thread
from uuid import uuid4

from codebuddy_runner import load_sdk
from kumo_protocol import validate_events


class Mock(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        size = int(self.headers.get("Content-Length", "0"))
        if self.path != "/v1/chat/completions" or not 0 < size <= 2_000_000:
            self.send_error(400)
            return
        request = json.loads(self.rfile.read(size))
        self.server.calls.append(request)
        self.server.authorized.append(self.headers.get("Authorization") == "Bearer kumo-mock")
        if getattr(self.server, "deny", False):
            self.send_error(401, "private-upstream-marker")
            return
        if getattr(self.server, "hold", None):
            self.server.hold.wait(20)
            return
        if getattr(self.server, "gate", None):
            self.server.gate.wait(20)
        reply = self.server.reply
        chunk = {"id": "local-response", "model": "fixture", "created": 1,
                 "usage": {"prompt_tokens": 31, "completion_tokens": 7, "total_tokens": 38}}
        if request.get("stream"):
            parts = [
                {"delta": {"role": "assistant", "content": reply}, "finish_reason": None},
                {"delta": {}, "finish_reason": "stop"},
            ]
            if getattr(self.server, "tool", None) and len(self.server.calls) == 1:
                call = {"index": 0, "id": "sample", "type": "function",
                        "function": {"name": self.server.tool, "arguments": "{}"}}
                parts = [{"delta": {"role": "assistant", "tool_calls": [call]}, "finish_reason": None},
                         {"delta": {}, "finish_reason": "tool_calls"}]
            value = "".join("data: " + json.dumps(dict(chunk, object="chat.completion.chunk",
                            choices=[dict(index=0, **item)])) + "\n\n" for item in parts)
            body = (value + "data: [DONE]\n\n").encode()
            mime = "text/event-stream"
        else:
            choice = {"index": 0, "message": {"role": "assistant", "content": reply}, "finish_reason": "stop"}
            body = json.dumps(dict(chunk, object="chat.completion", choices=[choice])).encode()
            mime = "application/json"
        self.send_response(200)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def check(value, message):
    if not value:
        raise RuntimeError(message)


def run(server, request, required, forbidden):
    server.calls, server.authorized = [], []
    server.reply = "response-" + uuid4().hex
    env = dict(HOME="/tmp", KUMO_MOCK="1", KUMO_MODEL_ID="fixture",
               KUMO_MODEL_URL=f"http://127.0.0.1:{server.server_port}/v1/chat/completions")
    p = subprocess.run([sys.executable, "-I", "-B", "-u", "codebuddy_runner.py"],
                       input=(json.dumps(request) + "\n").encode(), capture_output=True, env=env, timeout=85)
    events = [json.loads(row) for row in p.stdout.splitlines()]
    print("Worker exit", p.returncode, "events", [e.get("type") for e in events],
          "progress", [e["stage"] for e in events if "stage" in e], "requests", len(server.calls), flush=True)
    check(p.returncode == 0, "Worker process failed")
    last = validate_events(request, events)
    check(last.get("output") == server.reply, "Expected the unique mock response")
    check(server.calls and all(server.authorized), "Missing test credential")
    received = json.dumps(server.calls)
    check(all(token in received for token in required), "Missing expected input marker")
    check(not any(token in received for token in forbidden), "Cross-role input leak")
    check(not any(call.get("tools") or call.get("functions") for call in server.calls), "Unexpected tools")


if __name__ == "__main__":
    check(set(os.listdir("/sys/class/net")) == {"lo"}, "Use a network-disabled test container")
    sdk, _, cli = load_sdk()
    result = subprocess.run([cli, "--version"], capture_output=True, text=True, timeout=20)
    result.check_returncode()
    version = re.search(r"\d+\.\d+\.\d+", result.stdout + result.stderr)
    check(version, "Missing CLI version")
    print("Python", sys.version.split()[0], "SDK", sdk.__version__, "CLI", version[0], flush=True)
    check(version[0] == "2.191.3", "Unexpected bundled CLI")
    with ThreadingHTTPServer(("127.0.0.1", 0), Mock) as http:
        Thread(target=http.serve_forever, daemon=True).start()
        private = [uuid4().hex for _ in range(3)]
        approved = uuid4().hex
        run(http, dict(protocol=1, runId="r1", attemptId="a1", inputVersion=1,
                       role="analyst", action="revise", instruction="update", inputText=private[0],
                       feedback=private[1], history=[dict(instruction=private[2], output="prior")]),
            private, [approved])
        run(http, dict(protocol=1, runId="r2", attemptId="a2", inputVersion=2,
                       role="designer", action="design", instruction="design", inputText=approved),
            [approved], private)
        http.shutdown()
    print("PASS: SDK + real CLI + isolated mock, role markers and no advertised tools")
