"""Synthetic loopback MCP only. Opt into the real SDK replay inside the isolated image."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
from threading import Thread
import unittest
from unittest.mock import patch

from codebuddy_runner import invoke_remote, remote_config
from kumo_protocol import parse_request, validate_events

KEY = "ma123456789ab.read"
TOOL = {"name": "read", "description": "Approved tool", "inputSchema": {"type": "object", "properties": {}}}
TOKEN = "synthetic-authorization"
REQUEST = {"protocol": 1, "runId": "run", "attemptId": "attempt", "action": "invoke",
           "role": "writer", "inputVersion": 0, "instruction": "Use the permitted tool.", "mcpTools": [KEY]}


class Endpoint(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        method = body["method"]
        if (self.path != "/mcp" or self.headers.get("Authorization") != "Bearer " + TOKEN
                or method != "initialize" and (self.headers.get("MCP-Session-Id") != "session"
                                               or self.headers.get("MCP-Protocol-Version") != "2025-06-18")):
            self.send_error(401)
            return
        if method == "initialize":
            result = {"protocolVersion": "2025-06-18", "capabilities": {"tools": {}}}
        elif method == "notifications/initialized":
            self.send_response(202)
            self.end_headers()
            return
        elif method == "tools/list":
            result = {"tools": [self.server.tool, dict(TOOL, name="not_authorized")]}
        elif method == "tools/call":
            self.server.calls.append(body["params"])
            result = {"content": [{"type": "text", "text": "RPC-REPLY-42"}]}
        else:
            self.send_error(400)
            return
        data = json.dumps({"jsonrpc": "2.0", "id": body["id"], "result": result})
        self.send_response(200)
        if method == "initialize":
            self.send_header("MCP-Session-Id", "session")
            self.send_header("Content-Type", "application/json")
        else:
            self.send_header("Content-Type", "text/event-stream")
            data = ": ping\r\n\r\ndata: " + data + "\r\n\r\n"
        self.end_headers()
        self.wfile.write(data.encode())


def start(server):
    server.calls, server.tool = [], TOOL
    Thread(target=server.serve_forever, daemon=True).start()
    return {"url": f"http://127.0.0.1:{server.server_port}/mcp", "token": TOKEN, "tool": TOOL}


class ToolTest(unittest.TestCase):
    def test_pinned_endpoint_and_exact_set(self):
        self.assertEqual(parse_request(json.dumps(REQUEST)), REQUEST)
        with self.assertRaises(ValueError):
            parse_request(json.dumps(dict(REQUEST, mcpTools=[KEY, KEY])))
        with ThreadingHTTPServer(("127.0.0.1", 0), Endpoint) as server:
            entry = start(server)
            with patch.dict(os.environ, KUMO_MCP_CONFIG=json.dumps({KEY: entry})):
                self.assertEqual(remote_config([KEY], "1")[KEY], entry)
                for selected, mock in [([], "1"), (["mb123456789ab.read"], "1"), ([KEY], "0")]:
                    with self.assertRaises(ValueError):
                        remote_config(selected, mock)
            self.assertEqual(invoke_remote(entry, {})["content"][0]["text"], "RPC-REPLY-42")
            server.tool = dict(TOOL, description="changed")
            with self.assertRaises(ValueError):
                invoke_remote(entry, {})
            self.assertEqual(server.calls, [{"name": "read", "arguments": {}}])
            server.shutdown()


def verify_remote():
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
    from verify_codebuddy import Mock, check
    check(set(os.listdir("/sys/class/net")) == {"lo"}, "Use a network-disabled container")
    with ThreadingHTTPServer(("127.0.0.1", 0), Mock) as model, ThreadingHTTPServer(("127.0.0.1", 0), Endpoint) as remote:
        entry = start(remote)
        Thread(target=model.serve_forever, daemon=True).start()
        for mode in ("remote", "builtin", "drift"):
            builtin = mode == "builtin"
            if mode == "drift":
                remote.tool = dict(TOOL, description="unexpected change")
            model.calls, model.authorized, model.reply = [], [], "ok"
            model.tool = "mcp__kumo__read_policy" if builtin else "mcp__kumo__remote_1"
            request = dict(REQUEST, model="service", mcpTools=["kumo.read_policy"] if builtin else [KEY])
            env = dict(KUMO_MOCK="1", KUMO_MODEL_REF="service", KUMO_MODEL_ID="fixture",
                       KUMO_MODEL_URL=f"http://127.0.0.1:{model.server_port}/v1", KUMO_MODEL_THINKING="high")
            if builtin:
                env["KUMO_MCP_TOOLS"] = "kumo.read_policy"
            else:
                env["KUMO_MCP_CONFIG"] = json.dumps({KEY: entry})
            process = subprocess.run([sys.executable, "-I", "-B", "-u", "codebuddy_runner.py"], env=env,
                                     input=(json.dumps(request) + "\n").encode(), capture_output=True, timeout=85)
            last = validate_events(request, [json.loads(line) for line in process.stdout.splitlines()])
            if mode == "drift":
                check(last["type"] == "failed", "A changed tool must fail the attempt")
                continue
            check(last.get("output") == model.reply and len(model.calls) == 2, "Tool round trip failed")
            check(all([t["function"]["name"] for t in c.get("tools", [])] == [model.tool]
                      and c["model"] == "fixture" and c["reasoning_effort"] == "high" for c in model.calls),
                  "Unexpected tool or model configuration")
            marker = "KUMO-POLICY-RO-1" if builtin else "RPC-REPLY-42"
            check(marker in json.dumps(model.calls[1]) and TOKEN not in json.dumps(model.calls)
                  and TOKEN.encode() not in process.stdout + process.stderr, "Unexpected credential or missing reply")
        check(remote.calls == [{"name": "read", "arguments": {}}], "Unexpected remote tool invocation")
        model.shutdown()
        remote.shutdown()
    print("PASS: scoped remote MCP and built-in policy via isolated SDK + CLI")


if __name__ == "__main__":
    if sys.argv[1:] == ["--verify-remote"]:
        verify_remote()
    else:
        unittest.main()
