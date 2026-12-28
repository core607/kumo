"""Version 1 of the one-attempt request and event stream."""

import json
import re
from collections.abc import Iterable

IDENTITY = ("protocol", "runId", "attemptId", "inputVersion")
REQUIRED = {*IDENTITY, "role", "action", "instruction"}
OPTIONAL = {"inputText", "feedback", "history", "guidance", "model", "skillText", "mcpTools"}
ERRORS = ("invalid_input", "sdk_error", "execution_failed", "timeout", "model_auth", "environment_unavailable")


def _require(valid):
    if not valid:
        raise ValueError("Invalid Kumo protocol message")


def _unique(pairs):
    obj = dict(pairs)
    _require(len(obj) == len(pairs))
    return obj


def _text(value, *, nonempty=False):
    _require(isinstance(value, str) and (not nonempty or value.strip()))
    value.encode("utf-8")  # Reject unpaired surrogates escaped in JSON.


def parse_request(line: bytes | str) -> dict:
    """Decode one UTF-8 JSON line. Do not include payloads in diagnostics."""
    if isinstance(line, bytes):
        line = line.decode("utf-8")
    _require(isinstance(line, str))
    line = line.removesuffix("\n").removesuffix("\r")
    _require("\n" not in line and "\r" not in line)
    req = json.loads(line, object_pairs_hook=_unique)
    _require(isinstance(req, dict) and REQUIRED <= req.keys() <= REQUIRED | OPTIONAL)
    _require(type(req["protocol"]) is int and req["protocol"] == 1)
    version = req["inputVersion"]
    _require(type(version) is int and 0 <= version <= 2147483647)
    for key in ("runId", "attemptId"):
        _text(req[key], nonempty=True)
    _text(req["instruction"])
    if "guidance" in req:
        _text(req["guidance"])
        _require(len(req["guidance"]) <= 2000)
    if "model" in req:
        _text(req["model"], nonempty=True)
        _require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.:/-]{0,127}", req["model"]))
    if "skillText" in req:
        _text(req["skillText"], nonempty=True)
        _require(len(req["skillText"]) <= 34000)
    if "mcpTools" in req:
        tools = req["mcpTools"]
        _require(isinstance(tools, list) and 1 <= len(tools) <= 8)
        _require(all(isinstance(key, str) and (key == "kumo.read_policy" or
                     re.fullmatch(r"m[0-9a-f]{12}\.[A-Za-z0-9_.-]{1,64}", key)) for key in tools))
        _require(len(set(tools)) == len(tools))
    if req["action"] == "design":
        _require(req["role"] == "designer" and version > 0 and not {"feedback", "history"} & req.keys())
        _text(req.get("inputText"), nonempty=True)
    else:
        if req["action"] == "invoke":
            _text(req["role"])
            _require(re.fullmatch(r"[a-z][a-z0-9_-]{0,39}", req["role"]) and version == 0
                     and req["instruction"].strip() and not {"feedback", "inputText"} & req.keys())
        else:
            _require(req["role"] == "analyst" and req["action"] in ("draft", "ask", "revise"))
        for key in ("inputText", "feedback"):
            if key in req:
                _text(req[key])
        history = req.get("history", [])
        _require(isinstance(history, list))
        for turn in history:
            _require(isinstance(turn, dict) and turn.keys() == {"instruction", "output"})
            _text(turn["instruction"])
            _text(turn["output"])
    return req


def _check_event(request, item):
    _require(isinstance(item, dict) and "type" in item)
    for key in IDENTITY:
        _require(type(item.get(key)) is type(request[key]) and item[key] == request[key])
    kind = item["type"]
    keys = {*IDENTITY, "type"}
    if kind == "progress":
        _require(item.keys() == keys | {"stage"} and item["stage"] in ("started", "working"))
    elif kind == "result":
        if "usage" in item:
            keys.add("usage")
            usage = item["usage"]
            _require(isinstance(usage, dict) and usage.keys() == {"inputTokens", "outputTokens"})
            _require(all(type(n) is int and 0 <= n <= 2147483647 for n in usage.values()))
        _require(item.keys() == keys | {"output"})
        _text(item["output"], nonempty=True)
    elif kind == "failed":
        _require(item.keys() == keys | {"error"} and item["error"] in ERRORS)
    else:
        _require(kind == "cancelled" and item.keys() == keys)


def event(request: dict, kind: str, **fields) -> dict:
    """Build a correlated event from a parsed request."""
    _require(not fields.keys() & {*IDENTITY, "type"})
    item = {key: request[key] for key in IDENTITY}
    item.update(type=kind, **fields)
    _check_event(request, item)
    return item


def validate_events(request: dict, events: Iterable[dict]) -> dict:
    """Drain the stream before accepting the single terminal event."""
    terminal = None
    for item in events:
        _require(terminal is None)
        _check_event(request, item)
        if item["type"] != "progress":
            terminal = item
    _require(terminal is not None)
    return terminal
