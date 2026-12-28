"""Carry a single attempt over Kubernetes exec. Only loopback is used within the Pod."""
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import time

ADDRESS = ("127.0.0.1", int(os.getenv("KUMO_CHANNEL_PORT", "19853")))
LIMIT = 1 << 20
VARIABLES = {"KUMO_MODEL_REF", "KUMO_MODEL_ID", "KUMO_MODEL_URL", "KUMO_MODEL_KEY", "KUMO_MODEL_THINKING",
             "KUMO_MODEL_CONTEXT", "KUMO_MODEL_OUTPUT", "KUMO_MODEL_TOOLS", "KUMO_MCP_TOOLS", "KUMO_MCP_CONFIG"}


def unpack(data):
    """Only the one-shot child gets runtime credentials. The Worker protocol stays unchanged."""
    message = json.loads(data)
    if "kumoEnvironment" not in message:
        return data, None
    env = message["kumoEnvironment"]
    if (set(message) != {"kumoEnvironment", "attempt"} or not isinstance(env, dict)
            or not env.keys() <= VARIABLES or not all(isinstance(v, str) for v in env.values())):
        raise ValueError("Invalid worker configuration")
    request = json.dumps(message["attempt"], ensure_ascii=False, separators=(",", ":")).encode() + b"\n"
    return request, {**os.environ, **env}


def attach():
    # The controller closes stdin after its single LF-terminated record.
    data = sys.stdin.buffer.read(LIMIT + 1)
    if len(data) > LIMIT or not data.endswith(b"\n") or data.count(b"\n") != 1:
        return 2
    for _ in range(50):
        try:
            conn = socket.create_connection(ADDRESS, timeout=1)
            break
        except OSError:
            time.sleep(0.2)
    else:
        return 3
    with conn:
        conn.settimeout(int(os.getenv("KUMO_CHANNEL_TIMEOUT", "180")))
        conn.sendall(data)
        conn.shutdown(socket.SHUT_WR)
        with conn.makefile("rb") as stream:
            for line in stream:
                sys.stdout.buffer.write(line)
                sys.stdout.buffer.flush()
    return 0


def serve():
    entry = {"python-probe": "probe.py", "codebuddy": "codebuddy_runner.py",
             "custom": "custom_runner.py"}[os.environ["KUMO_PROVIDER"]]
    with socket.socket() as server:
        server.bind(ADDRESS)
        server.listen(1)
        server.settimeout(120)
        conn, _ = server.accept()
    with conn:
        conn.settimeout(15)
        with conn.makefile("rb") as stream:
            data = stream.read(LIMIT + 1)
        if len(data) > LIMIT or not data.endswith(b"\n") or data.count(b"\n") != 1:
            return 2
        data, env = unpack(data)
        path = "/opt/kumo/worker/custom_runner.py" if entry == "custom_runner.py" else str(Path(__file__).with_name(entry))
        command = [sys.executable, "-I", "-B", "-u", "-X", "utf8", path]
        # Only the attached stream receives the reply. Do not send task data to Pod logs.
        with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, env=env) as child:
            try:
                child.stdin.write(data)
                child.stdin.close()
                while line := child.stdout.readline(LIMIT + 1):
                    if len(line) > LIMIT or not line.endswith(b"\n"):
                        return 4
                    conn.sendall(line)
                code = child.wait(timeout=5)
            finally:
                if child.poll() is None:
                    child.kill()
    # Give the kubelet time to relay the exec exit status before the Pod terminates.
    time.sleep(2)
    return code


if __name__ == "__main__":
    try:
        sys.exit(attach() if sys.argv[1:] == ["attach"] else serve())
    except Exception:
        sys.exit(1)
