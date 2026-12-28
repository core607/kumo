"""Disposable, credential-free Python child used only by PythonTransportTest."""

import json
import os
from pathlib import Path
import subprocess
import sys
import time


def send(**event):
    wire = json.dumps({**identity, **event}, ensure_ascii=False).encode("utf-8")
    sys.stdout.buffer.write(wire + b"\n")
    sys.stdout.buffer.flush()


mode, marker = sys.argv[1:]
if mode == "echo":
    # Fill both pipes before reading a request larger than either pipe.
    sys.stderr.buffer.write(b"private-stderr" * 32768)
    sys.stdout.buffer.write(b" " * 262144)
    sys.stdout.buffer.flush()

request = json.loads(sys.stdin.buffer.read().decode("utf-8"))
identity = {key: request[key] for key in ("protocol", "runId", "attemptId", "inputVersion")}
pids = [os.getpid()]
if mode == "hang":
    cli = subprocess.Popen(
        [sys.executable, "-I", "-c", "import time; time.sleep(30)"],
        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    pids.append(cli.pid)
Path(marker).write_text(" ".join(map(str, pids)), encoding="ascii")
send(type="progress", stage="started")

if mode == "hang":
    # The parent must not commit a provisional result before exit.
    send(type="result", output="unconfirmed")
    time.sleep(30)
elif mode == "echo":
    send(type="progress", stage="working")
    send(type="result", output=request["instruction"])
elif mode == "malformed":
    sys.stdout.buffer.write(b"private-malformed\n")
elif mode == "old":
    send(type="result", attemptId="obsolete", output="private")
elif mode == "protocol":
    send(type="result", protocol=2, output="private")
elif mode == "version":
    send(type="result", inputVersion=99, output="private")
elif mode == "empty":
    send(type="result", output="  ")
elif mode == "duplicate":
    send(type="result", output="private")
    send(type="result", output="private")
elif mode == "exit":
    send(type="result", output="private")
    sys.exit(19)
elif mode != "missing":
    sys.exit(22)
