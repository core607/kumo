"""Run the Worker contracts plus file-based and console-managed access checks."""
from contextlib import contextmanager
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
from tempfile import TemporaryDirectory
import time


def check(condition):
    if not condition:
        raise AssertionError("Unexpected access response")


@contextmanager
def serve(command, root, settings, provider):
    config = root / "access.json"
    config.write_text(json.dumps(settings), encoding="utf-8")
    env = dict(os.environ, KUMO_ACCESS_FILE=str(config), KUMO_ACCESS_PROVIDER=provider, KUMO_PYTHON=sys.executable)
    with subprocess.Popen([*command, "--port", "0", "--data", str(root)], env=env,
                          stdout=subprocess.PIPE) as process:
        try:
            yield int(process.stdout.readline().strip().split(b":")[-1])
        finally:
            process.terminate()
            process.wait(8)


class Client:
    def __init__(self, port, key, project):
        self.port = port
        self.key = key
        self.project = project

    def call(self, path, expected, request=None, key=""):
        headers = {"Authorization": "Bearer " + self.key, "Content-Type": "application/json",
                   "Idempotency-Key": key}
        connection = HTTPConnection("127.0.0.1", self.port, timeout=8)
        try:
            connection.request("POST" if request else "GET", path, json.dumps(request) if request else None, headers)
            response = connection.getresponse()
            check(response.status == expected)
            return json.loads(response.read())
        finally:
            connection.close()

    def submit(self, key, text, node="analysis", expected=202, **fields):
        data = dict(projectId=self.project, requirementId="same-id", node=node, instruction=text)
        return self.call("/runs", expected, {**data, **fields}, key).get("runId")

    def wait(self, run):
        for _ in range(160):
            steps = self.call("/runs/" + run, 200)
            if all(s["result"] for s in steps):
                return steps
            time.sleep(.08)
        raise TimeoutError("No terminal state")


def settings():
    apps, agents = [], []
    for name in ("north", "south"):
        credential = "KUMO_CLIENT_" + name.upper()
        os.environ[credential] = secrets.token_hex(24)
        routes = [dict(projectId=name, node="analysis", agentId=name, source=None),
                  dict(projectId=name, node="design", agentId="designer", source="analysis")]
        if name == "north":
            routes.append(dict(projectId="shared", node="analysis", agentId=name, source=None))
        apps.append(dict(id=name, credential=credential, enabled=True, quota=2, routes=routes))
    for name in ("north", "south", "designer"):
        agents.append(dict(agentId=name, agentVersion=1, environmentId="standard", environmentVersion=1,
                           timeoutSeconds=15, model="", guidance="Role " + name))
    return dict(applications=apps, agents=agents)


def replay(root, provider, command):
    config = settings()
    north = os.environ["KUMO_CLIENT_NORTH"]
    with serve(command, root, config, provider) as port:
        a = Client(port, north, "north")
        b = Client(port, os.environ["KUMO_CLIENT_SOUTH"], "south")
        Client(port, "invalid", "north").submit("1", "x", expected=401)
        first = a.submit("1", "图书预约")
        check(first == a.submit("1", "图书预约"))
        a.submit("1", "conflict", expected=409)
        other = b.submit("1", "会议室报修")
        a.submit("x", "bad project", projectId="south", expected=403)
        a.submit("y", "bad node", "unknown", expected=403)
        b.call("/runs/" + first, 404)
        other_project = Client(port, north, "shared")
        isolated, = other_project.wait(other_project.submit("1", "other"))
        check(isolated["result"]["output"] == "north / 0\nother")
        draft, = a.wait(first)
        second, = b.wait(other)
        check(draft["provider"] == provider and draft["version"] == 1)
        check(isolated["sessionId"] != draft["sessionId"])
        check(second["result"]["output"] == "south / 0\n会议室报修")
        b.submit("z", "cross", "design", 403, artifactId=draft["artifactId"])
        a.submit("z", "cross", "design", 403, artifactId=draft["artifactId"], requirementId="elsewhere")
        question, = a.wait(a.submit("2", "private-question", intent="ask"))
        check(question["version"] == 0 and not question["artifactId"])
    with serve(command, root, config, provider) as port:
        a = Client(port, north, "north")
        check(first == a.submit("1", "图书预约"))
        revision, = a.wait(a.submit("3", "new-revision"))
        check(revision["sessionId"] == draft["sessionId"] and revision["version"] == 2)
        check(revision["result"]["output"].startswith("north / 2"))
        design, = a.wait(a.submit("4", "design", "design", artifactId=draft["artifactId"]))
        output = design["result"]["output"]
        check(output.startswith("designer / 0") and "图书预约" in output)
        check("new-revision" not in output and "private-question" not in output)
        fresh, = a.wait(a.submit("5", "fresh", restart=True))
        check(fresh["sessionId"] != draft["sessionId"] and fresh["version"] == 1)
        check(fresh["result"]["output"] == "north / 0\nfresh")
        check(len(list((root / "submissions").glob("*.json"))) == 7 and not (root / "case.json").exists())
        print("PASS", provider, "two clients, replay, isolation, restart, pinned handoff")


if __name__ == "__main__":
    for backend in ("jvm-probe", "python-probe"):
        with TemporaryDirectory() as data:
            replay(Path(data), backend, sys.argv[1:])

    # Launch the console scenarios in isolated processes: their temporary settings must
    # not inherit the file clients or activate a developer's real model or database.
    root = Path(__file__).resolve().parents[1]
    env = {k: v for k, v in os.environ.items() if not k.startswith("KUMO_")}
    subprocess.run([sys.executable, "-m", "unittest", "discover"], cwd=root / "worker", env=env, check=True)
    for script in ("verify_managed.py", "verify_roles.py"):
        subprocess.run([sys.executable, str(root / "scripts" / script), *sys.argv[1:]], env=env, check=True)
