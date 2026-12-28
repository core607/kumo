"""Observe real stdin at an isolated probe while the operator replaces the catalog."""
import json
import os
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import time

from verify_access import Client, check, serve, settings


PROBE = """
import json, os, sys, time
from pathlib import Path
from unittest.mock import patch
import io, runpy

raw = sys.stdin.buffer.read()
msg = json.loads(raw)
if any(key.startswith("KUMO_") for key in os.environ):
    raise RuntimeError("Unexpected server variables")
Path(msg["runId"] + ".json").write_bytes(raw)
while msg["instruction"] == "hold" and Path("hold").exists():
    time.sleep(.02)
with patch("sys.stdin", io.TextIOWrapper(io.BytesIO(raw))):
    runpy.run_path("worker/original.py")
if msg["instruction"] == "fail-after-output":
    raise SystemExit(7)
"""


def replace(root, config):
    staging = root / "staging.json"
    staging.write_text(json.dumps(config), encoding="utf-8")
    staging.replace(root / "access.json")


def verify(root, command):
    config = settings()
    north, south = config["applications"]
    north["quota"] = 1
    north["routes"].append(dict(projectId="north", node="acceptance", agentId="north", source=None))
    folder = root / "worker"
    folder.mkdir()
    (folder / "original.py").write_bytes(Path("worker/access_probe.py").read_bytes())
    (folder / "access_probe.py").write_text(PROBE, encoding="utf-8")
    before = Path.cwd()
    try:
        os.chdir(root)
        with serve(command, root, config, "python-probe") as port:
            a = Client(port, os.environ[north["credential"]], "north")
            b = Client(port, os.environ[south["credential"]], "south")
            prior, = a.wait(a.submit("1", "old-private"))
            other, = b.wait(b.submit("1", "separate"))
            check(json.loads(Path(other["runId"] + ".json").read_bytes())["guidance"] == "Role south")
            marker = root / "hold"
            marker.touch()
            waiting = a.submit("2", "hold", "acceptance")
            try:
                step, = a.call("/runs/" + waiting, 200)
                gate = Path(step["runId"] + ".json")
                for _ in range(200):
                    if gate.exists():
                        break
                    time.sleep(.025)
                check(gate.exists())
                old = a.submit("3", "queued")
                queued, = a.call("/runs/" + old, 200)
                check(queued["status"] == "queued" and not Path(queued["runId"] + ".json").exists())
                north["routes"][0]["agentId"] = "auditor"
                config["agents"].append(dict(agentId="auditor", agentVersion=2, environmentId="isolated",
                                             environmentVersion=3, timeoutSeconds=10, guidance="Check only", model=""))
                replace(root, config)
                check(a.submit("3", "queued") == old)
            finally:
                marker.unlink(missing_ok=True)
            a.wait(waiting)
            pinned, = a.wait(old)
            new, = a.wait(a.submit("4", "new-role"))
            original = json.loads(Path(pinned["runId"] + ".json").read_bytes())
            replacement = json.loads(Path(new["runId"] + ".json").read_bytes())
            check(pinned["sessionId"] == prior["sessionId"] and original["guidance"] == "Role north")
            check(original["history"][0]["instruction"] == "old-private" and pinned["environmentVersion"] == 1)
            check(new["sessionId"] != pinned["sessionId"] and "history" not in replacement)
            check(new["environmentVersion"] == 3 and new["agentVersion"] == 2)
            check(replacement["guidance"] == "Check only" and replacement["role"] == "auditor")
            check(a.wait(old) == [pinned])
            invalid = {"applications": [], "agents": ["unreadable"]}
            replace(root, invalid)
            a.call("/runs/" + old, 503)
            a.submit("5", "check", expected=503)
            north["routes"] = [r for r in north["routes"] if r["node"] == "acceptance"]
            replace(root, config)
            a.call("/runs/" + old, 404)
            a.submit("5", "blocked", expected=403)
            a.submit("3", "queued", expected=403)
            north["enabled"] = False
            replace(root, config)
            a.call("/runs/" + waiting, 401)
            check(b.wait(b.submit("1", "separate")) == [other])
            failed = b.submit("failure", "fail-after-output")
            result, = b.wait(failed)
            check(result["status"] == "failed" and not result["artifactId"] and result["version"] == 0)
            check(result["result"]["diagnostic"]["retryable"] is False)
        with serve(command, root, config, "python-probe") as port:
            b = Client(port, os.environ[south["credential"]], "south")
            check(b.submit("failure", "fail-after-output") == failed and b.wait(failed) == [result])
            resumed, = b.wait(b.submit("resume", "resume"))
            check(resumed["sessionId"] == other["sessionId"] and resumed["version"] == 2)
            accepted = json.loads(Path(resumed["runId"] + ".json").read_bytes())
            check([turn["instruction"] for turn in accepted["history"]] == ["separate"])
            check(len(list((root / "submissions").glob("*.json"))) == 7)
    finally:
        os.chdir(before)
    print("PASS: queued attempt retained role and history, new role isolated, removed node denied, restart after failure")


if __name__ == "__main__":
    if len(sys.argv) != 4 or sys.argv[2] != "-jar":
        raise SystemExit("Use java -jar target/kumo.jar")
    with TemporaryDirectory() as folder:
        verify(Path(folder), [sys.argv[1], "-jar", str(Path(sys.argv[3]).resolve())])
