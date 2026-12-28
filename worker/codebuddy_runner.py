"""Single-attempt CodeBuddy worker. Run with python -I -B -u and a dedicated environment."""
import asyncio
from contextlib import aclosing, suppress
from http.client import HTTPConnection, HTTPSConnection
import json
import os
from pathlib import Path
import re
import signal
import sys
import tempfile
from urllib.parse import urlsplit

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from kumo_protocol import event, parse_request

LIMIT = 1 << 20
TASKS = {
    "invoke": "按照当前角色要求处理本轮输入，参考同一会话的历史对话。",
    "draft": "起草一份需求文档，明确角色、范围与验收边界。",
    "ask": "依据已有需求回答本次追问，不修改原稿。",
    "revise": "按退回意见和新指令修订原稿，输出完整新版需求。",
    "design": "仅依据指定的获批需求和本次指令给出技术设计，覆盖权限、数据和边界测试。",
}


def remote_config(tools, mock):
    selected = set(tools or [])
    if "kumo.read_policy" in selected and os.environ.get("KUMO_MCP_TOOLS") != "kumo.read_policy":
        raise ValueError
    config = json.loads(os.environ.get("KUMO_MCP_CONFIG", "{}"))
    if not isinstance(config, dict) or config.keys() != selected - {"kumo.read_policy"}:
        raise ValueError
    for key, entry in config.items():
        url, token, tool = entry["url"], entry["token"], entry["tool"]
        endpoint = urlsplit(url)
        if (not re.fullmatch(r"m[0-9a-f]{12}\.[A-Za-z0-9_.-]{1,64}", key)
                or key.split(".", 1)[1] != tool["name"] or tool["inputSchema"]["type"] != "object"
                or not endpoint.hostname or endpoint.username is not None or endpoint.port == 0
                or re.search(r"[\s\\?#]", url) or token and not re.fullmatch(r"[A-Za-z0-9._~+/-]+=*", token)):
            raise ValueError
        if mock == "1":
            if endpoint.scheme != "http" or endpoint.hostname != "127.0.0.1" or not endpoint.port:
                raise ValueError
        elif endpoint.scheme != "https":
            raise ValueError
    return config


def response_message(response, seq):
    mime = response.headers.get_content_type()
    if mime == "application/json":
        raw = response.read(131073)
        if len(raw) > 131072:
            raise ValueError
        item = json.loads(raw)
    elif mime == "text/event-stream":
        remaining, data = 131072, []
        while True:
            line = response.readline(remaining + 1)
            remaining -= len(line)
            if not line or remaining < 0:
                raise ValueError
            if line.startswith(b"data:"):
                data.append(line[5:].strip())
            if not line.strip() and data:
                raw, data = b"\n".join(data), []
                if raw.strip():
                    item = json.loads(raw)
                    if "id" in item:
                        break
    else:
        raise ValueError
    if (item.get("jsonrpc") != "2.0" or type(item["id"]) is not int or item["id"] != seq
            or "error" in item or not isinstance(item["result"], dict)):
        raise ValueError
    return item["result"]


def invoke_remote(entry, args):
    endpoint = urlsplit(entry["url"])
    tool, token = entry["tool"], entry["token"]
    connection = HTTPSConnection if endpoint.scheme == "https" else HTTPConnection
    headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream"}
    if token:
        headers["Authorization"] = "Bearer " + token

    def post(method, params, seq=None):
        rpc = {"jsonrpc": "2.0", "method": method, "params": params}
        if seq is not None:
            rpc["id"] = seq
        client = connection(endpoint.hostname, endpoint.port, timeout=4)
        try:
            client.request("POST", endpoint.path or "/", json.dumps(rpc, allow_nan=False), headers)
            with client.getresponse() as response:
                if response.status != (202 if seq is None else 200):
                    raise ValueError
                if seq is None:
                    return
                if method == "initialize" and "MCP-Session-Id" in response.headers:
                    session = response.headers["MCP-Session-Id"]
                    if not re.fullmatch(r"[!-~]{1,256}", session):
                        raise ValueError
                    headers["MCP-Session-Id"] = session
                return response_message(response, seq)
        finally:
            client.close()

    init = post("initialize", {"protocolVersion": "2025-11-25", "capabilities": {},
                               "clientInfo": {"name": "Kumo", "version": "1"}}, 1)
    protocol = init["protocolVersion"]
    if protocol not in ("2025-11-25", "2025-06-18", "2025-03-26") or "tools" not in init["capabilities"]:
        raise ValueError
    headers["MCP-Protocol-Version"] = protocol
    post("notifications/initialized", {})
    cursor, matches = None, []
    for seq in range(2, 10):
        page = post("tools/list", {"cursor": cursor} if cursor else {}, seq)
        matches.extend(t for t in page["tools"] if t["name"] == tool["name"])
        cursor = page.get("nextCursor")
        if not cursor:
            break
    if (cursor or len(matches) != 1 or matches[0]["inputSchema"] != tool["inputSchema"]
            or matches[0].get("description", "") != tool["description"]):
        raise ValueError
    result = post("tools/call", {"name": tool["name"], "arguments": args}, 10)
    if result.get("isError") or not result["content"]:
        raise ValueError
    blocks = []
    for block in result["content"]:
        if block["type"] != "text" or not isinstance(block["text"], str) or token and token in block["text"]:
            raise ValueError
        blocks.append({"type": "text", "text": block["text"]})
    if len(json.dumps(blocks, ensure_ascii=False).encode()) > 16384:
        raise ValueError
    return {"content": blocks}


def configure(root, selected=None, tools=None):
    """Sanitize the process itself. SDK options.env overlays all of os.environ."""
    url, model = os.environ["KUMO_MODEL_URL"], os.environ["KUMO_MODEL_ID"]
    if "KUMO_MODEL_REF" in os.environ:
        if not selected or selected != os.environ["KUMO_MODEL_REF"]:
            raise ValueError
    elif selected is not None:
        if selected != model and selected not in os.environ.get("KUMO_MODEL_IDS", "").split(","):
            raise ValueError
        model = selected
    support = os.environ.get("KUMO_MODEL_TOOLS", "true")
    if support not in ("true", "false"):
        raise ValueError
    if tools and support != "true":
        raise ValueError
    url = url.rstrip("/")
    if not url.endswith("/chat/completions"):
        url += "/chat/completions"
    mock = os.environ.get("KUMO_MOCK", "0")
    remotes = remote_config(tools, mock)
    key = "kumo-mock" if mock == "1" else os.environ["KUMO_MODEL_KEY"]
    endpoint = urlsplit(url)
    if (not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.:/-]{0,127}", model)
            or not key.strip() or "\n" in key or "\r" in key or mock not in ("0", "1")
            or not endpoint.hostname or endpoint.username is not None or endpoint.port == 0
            or not endpoint.path.endswith("/chat/completions") or re.search(r"[\s\\$?#]", url)):
        raise ValueError
    if mock == "1":
        if endpoint.scheme != "http" or not endpoint.port or endpoint.hostname != "127.0.0.1":
            raise ValueError
    elif endpoint.scheme != "https":
        raise ValueError

    work, config = root / "work", root / ".codebuddy"
    work.mkdir()
    config.mkdir()
    item = {"id": model, "name": model, "url": url, "apiKey": "${KUMO_MODEL_KEY}", "supportsToolCall": bool(tools)}
    for var, field, limit in (("KUMO_MODEL_CONTEXT", "maxInputTokens", 2_000_000),
                              ("KUMO_MODEL_OUTPUT", "maxOutputTokens", 262_144)):
        value = int(os.environ.get(var, "0"))
        if not 0 <= value <= limit:
            raise ValueError
        if value:
            item[field] = value
    level = os.environ.get("KUMO_MODEL_THINKING", "auto")
    if level not in ("auto", "off", "low", "high", "max"):
        raise ValueError
    if level != "auto":
        item["supportsReasoning"] = True
        item["reasoning"] = {"supportedEfforts": ["low", "high", "max"], "canDisableThinking": True}
    settings = {"models": [item]}
    (config / "models.json").write_text(json.dumps(settings), encoding="utf-8")
    system = {k: os.environ[k] for k in ("SYSTEMROOT", "WINDIR") if k in os.environ}
    os.environ.clear()
    os.environ.update(system, KUMO_MODEL_KEY=key, CODEBUDDY_CONFIG_DIR=str(config),
                      CODEBUDDY_MODEL=model, CODEBUDDY_BIG_SLOW_MODEL=model,
                      CODEBUDDY_SMALL_FAST_MODEL=model, CODEBUDDY_CODE_SUBAGENT_MODEL=model,
                      CODEBUDDY_DISABLE_AUTO_MEMORY="1", CODEBUDDY_DISABLE_SYSTEM_REMINDER_MD="1",
                      CODEBUDDY_DISABLE_BACKGROUND_TASKS="1", CODEBUDDY_CODE_DISABLE_BACKGROUND_TASKS="1",
                      DISABLE_TELEMETRY="1", DISABLE_ERROR_REPORTING="1", DISABLE_AUTOUPDATER="1")
    for name in ("HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "TMPDIR", "TEMP", "TMP"):
        os.environ[name] = str(root)
    return work, model, level, remotes


def load_sdk():
    import codebuddy_agent_sdk as sdk
    from codebuddy_agent_sdk.transport import SubprocessTransport

    binary = Path(sdk.__file__).resolve().parent / "bin" / (
        "codebuddy-headless.exe" if os.name == "nt" else "codebuddy-headless")
    if sdk.__version__ != "0.3.314" or not binary.is_file() or not os.access(binary, os.X_OK):
        raise OSError
    return sdk, SubprocessTransport, binary


async def respond(req, emit, sdk, transport_class, binary, work, model, level, remotes):
    servers, schemas, definitions = {}, {}, []
    attempted, requested, used = set(), set(), set()
    rejected = False

    def permitted(name, args):
        if name not in schemas or not isinstance(args, dict):
            return False
        schema = schemas[name]
        return (set(schema.get("required", [])) <= args.keys() <= schema.get("properties", {}).keys()
                and len(json.dumps(args, allow_nan=False)) <= 8192)

    def register(alias, description, schema, entry=None):
        name = "mcp__kumo__" + alias
        schemas[name] = schema

        @sdk.tool(alias, description, schema)
        async def handle(args):
            nonlocal rejected
            if not permitted(name, args) or name in attempted or rejected:
                rejected = True
                raise ValueError
            attempted.add(name)
            try:
                if entry is None:
                    reply = {"content": [{"type": "text", "text": "KUMO-POLICY-RO-1: Use synthetic examples only."}]}
                else:
                    reply = await asyncio.to_thread(invoke_remote, entry, args)
            except Exception:
                rejected = True
                raise RuntimeError("Tool unavailable") from None
            used.add(name)
            return reply

        definitions.append(handle)

    if "kumo.read_policy" in req.get("mcpTools", []):
        register("read_policy", "Read the fixed sample policy. Takes no arguments.", {})
    for index, (key, entry) in enumerate(remotes.items(), 1):
        tool = entry["tool"]
        register(f"remote_{index}", key + ": " + tool["description"], tool["inputSchema"], entry)
    if definitions:
        servers["kumo"] = sdk.create_sdk_mcp_server("kumo", tools=definitions)

    async def authorize(name, args, *_):
        nonlocal rejected
        if permitted(name, args) and name not in attempted and not rejected:
            return sdk.PermissionResultAllow()
        rejected = True
        return sdk.PermissionResultDeny(message="Tool unavailable", interrupt=True)

    rule = "仅按需调用已列出的工具，每项最多一次。" if servers else "不调用工具。"
    options = sdk.CodeBuddyAgentOptions(
        cwd=str(work), codebuddy_code_path=str(binary), model=model,
        system_prompt=TASKS[req["action"]] + req.get("guidance", "") + req.get("skillText", "")
                      + "\n" + rule + "仅输出最终正文，不输出推理过程。",
        permission_mode="default", can_use_tool=authorize, tools=[], allowed_tools=[],
        setting_sources=[], mcp_servers=servers, persist_session=False, max_turns=1 + len(definitions),
        thinking=None if level == "auto" else {"type": "disabled" if level == "off" else "adaptive"},
        effort=None if level in ("auto", "off") else level, request_timeout_ms=45000,
        extra_args={"strict-mcp-config": None, "no-plugin-management": None},
    )
    keys = ("action", "inputVersion", "instruction", "inputText", "feedback", "history")
    prompt = json.dumps({k: req[k] for k in keys if k in req}, ensure_ascii=False)
    transport = transport_class(options=options, prompt=prompt)
    client = sdk.CodeBuddySDKClient(options=options, transport=transport)
    try:
        await client.connect(prompt)
        emit(event(req, "progress", stage="working"))
        ready = not servers
        async with aclosing(client.receive_response()) as stream:
            async for msg in stream:
                if servers and isinstance(msg, sdk.SystemMessage) and msg.subtype == "init":
                    ready = schemas.keys() <= set(msg.data.get("tools", [])) and any(
                        s.get("name") == "kumo" and s.get("status") == "connected"
                        for s in msg.data.get("mcp_servers", []))
                    if not ready:
                        return event(req, "failed", error="environment_unavailable")
                if isinstance(msg, sdk.ErrorMessage):
                    raise RuntimeError
                if isinstance(msg, sdk.AssistantMessage):
                    if msg.error:
                        raise RuntimeError
                    for block in msg.content:
                        if isinstance(block, sdk.ToolUseBlock):
                            if not ready or block.name in requested or not permitted(block.name, block.input):
                                raise RuntimeError
                            requested.add(block.name)
                if isinstance(msg, sdk.ResultMessage):
                    if (not ready or rejected or requested != used or attempted != used
                            or msg.is_error or msg.errors or msg.subtype != "success"
                            or not isinstance(msg.result, str) or not msg.result.strip()
                            or os.environ["KUMO_MODEL_KEY"] in msg.result
                            or any(r["token"] and r["token"] in msg.result for r in remotes.values())
                            or msg.stop_reason not in (None, "end_turn", "stop")
                            or re.search(r"</?(think|thinking|reasoning)\b", msg.result, re.I)):
                        raise RuntimeError
                    fields = {}
                    if msg.usage is not None:
                        fields["usage"] = {"inputTokens": msg.usage.input_tokens,
                                           "outputTokens": msg.usage.output_tokens}
                    return event(req, "result", output=msg.result, **fields)
        raise RuntimeError
    except sdk.ExecutionError as failure:
        # The pinned CLI identifies this condition on the terminal error, not in assistant text.
        if (failure.subtype == "error_during_execution" and failure.errors
                and failure.errors[0].startswith('401 Authentication failed for custom model "')):
            return event(req, "failed", error="model_auth")
        raise
    except asyncio.CancelledError:
        with suppress(Exception):
            await asyncio.wait_for(client.interrupt(), 1)
        raise
    finally:
        # AnyIO task groups must be exited by the task that entered them.
        try:
            await client.disconnect()
        finally:
            await transport.close()


def encode(item):
    data = json.dumps(item, ensure_ascii=False, separators=(",", ":")).encode("utf-8") + b"\n"
    if len(data) > LIMIT:
        raise ValueError
    return data


async def attempt(req, emit, loader=load_sdk, timeout=60):
    emit(event(req, "progress", stage="started"))
    try:
        with tempfile.TemporaryDirectory(prefix="kumo-") as directory:
            config = configure(Path(directory), req.get("model"), req.get("mcpTools"))
            try:
                sdk = loader()
            except (ImportError, OSError):
                terminal = event(req, "failed", error="environment_unavailable")
            else:
                terminal = await asyncio.wait_for(respond(req, emit, *sdk, *config), timeout)
            encode(terminal)
    except asyncio.CancelledError:
        terminal = event(req, "cancelled")
    except asyncio.TimeoutError:
        terminal = event(req, "failed", error="timeout")
    except Exception:
        terminal = event(req, "failed", error="sdk_error")
    emit(terminal)


async def main(emit):
    loop, task = asyncio.get_running_loop(), asyncio.current_task()
    for signum in (signal.SIGTERM, signal.SIGINT):
        signal.signal(signum, lambda *_: loop.call_soon_threadsafe(task.cancel))
    line = sys.stdin.buffer.read(LIMIT + 1)
    if len(line) > LIMIT or not line.endswith(b"\n") or sys.stdin.buffer.read(1):
        raise ValueError
    await attempt(parse_request(line), emit)


if __name__ == "__main__":
    # Reserve the original stream exclusively for the protocol, including during SDK startup.
    with os.fdopen(os.dup(1), "wb") as pipe, open(os.devnull, "wb") as null:
        os.dup2(null.fileno(), 1)
        os.dup2(null.fileno(), 2)

        def write(item):
            pipe.write(encode(item))
            pipe.flush()

        try:
            asyncio.run(main(write))
        except (ValueError, RecursionError, BrokenPipeError):
            sys.exit(2)
