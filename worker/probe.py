"""One deterministic protocol probe. Never opens a model connection."""

import json
import os
from pathlib import Path
import platform
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
from kumo_protocol import event, parse_request


def self_check():
    # Probe the environment transport. Harness dependencies belong to its own image.
    return json.dumps({"python": platform.python_version()})


def respond(req):
    if os.environ.get("KUMO_ENVIRONMENT_CHECK") == "1":
        return self_check()
    if any(k in req for k in ("model", "skillText", "mcpTools")):
        raise ValueError("Probe cannot apply SDK capabilities")
    action = req["action"]
    if action == "invoke":
        return f"测试回放 · 历史 {len(req.get('history', []))} 轮\n" + req["instruction"]
    if action == "draft":
        return "测试初稿 · " + req["instruction"]
    if action == "ask":
        return "测试追问 · " + req["instruction"] + "\n保留现有版本。"
    if action == "revise":
        count = len(req.get("history", []))
        if not req.get("inputText") or not req.get("feedback"):
            raise ValueError("missing review data")
        return f"测试修订稿 · {req['instruction']}\n已读取 {count} 条追问。"
    return "测试设计 · 仅依据批准稿\n" + req["inputText"]


def main():
    request = parse_request(sys.stdin.buffer.readline())

    def emit(kind, **fields):
        print(json.dumps(event(request, kind, **fields), ensure_ascii=False), flush=True)

    emit("progress", stage="started")
    # Leave a visible cancellation window on the test double.
    time.sleep(0.8)
    emit("progress", stage="working")
    try:
        emit("result", output=respond(request))
    except (ValueError, KeyError):
        emit("failed", error="invalid_input")


if __name__ == "__main__":
    main()
