"""No CLI, model, SDK installation or network is required for these adapter checks."""
import asyncio
import io
import json
import os
from pathlib import Path
import subprocess
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock, patch

from codebuddy_runner import LIMIT, attempt, encode, main
from kumo_protocol import validate_events

MOCK = {"KUMO_MOCK": "1", "KUMO_MODEL_URL": "http://127.0.0.1:9000/v1/chat/completions",
        "KUMO_MODEL_ID": "fixture"}
REQUEST = dict(protocol=1, runId="test-run", attemptId="try-1", inputVersion=2,
               role="designer", action="design", instruction="设计", inputText="预订\n限制 \"200\"")


class Result(SimpleNamespace):
    usage = None
    is_error, errors, subtype, stop_reason = False, None, "success", None


class Assistant(SimpleNamespace):
    error = None


class Fake:
    class ExecutionError(Exception):
        subtype = "error_during_execution"

        def __init__(self, message):
            self.errors = [message]

    CodeBuddyAgentOptions = PermissionResultDeny = SimpleNamespace
    AssistantMessage, ToolUseBlock, ErrorMessage, ResultMessage = Assistant, bytes, Exception, Result

    def __init__(self):
        self.responses = []
        self.transport = SimpleNamespace(close=AsyncMock())
        self.client = SimpleNamespace(connect=AsyncMock(), receive_response=self.stream,
                                      disconnect=AsyncMock(), interrupt=AsyncMock())

    def CodeBuddySDKClient(self, options, transport):
        self.options = options
        self.config = (Path(os.environ["CODEBUDDY_CONFIG_DIR"]) / "models.json").read_text(encoding="utf-8")
        return self.client

    async def stream(self):
        for message in self.responses:
            if isinstance(message, self.ExecutionError):
                raise message
            yield message

    def load(self):
        return self, lambda **_: self.transport, "fake"


class AdapterTest(unittest.IsolatedAsyncioTestCase):
    async def execute(self, fake, **kwargs):
        events = []
        with patch.dict(os.environ, MOCK):
            await attempt(REQUEST, events.append, fake.load, **kwargs)
        fake.client.disconnect.assert_awaited_once()
        fake.transport.close.assert_awaited_once()
        self.assertNotIn("private", json.dumps(events))
        return validate_events(REQUEST, events)

    async def test_design_and_isolation(self):
        fake = Fake()
        fake.responses = [Assistant(content=["private reasoning"]), Result(result="方案")]
        with patch.dict(os.environ, MOCK, CODEBUDDY_API_KEY="private", KUMO_MODEL_KEY="private"):
            events = []
            await attempt(REQUEST, events.append, fake.load)
            self.assertNotIn("CODEBUDDY_API_KEY", os.environ)
            self.assertEqual(os.environ["KUMO_MODEL_KEY"], "kumo-mock")
        self.assertEqual(validate_events(REQUEST, events)["output"], "方案")
        self.assertNotIn("private", json.dumps(events) + fake.config)
        self.assertEqual(json.loads(fake.config)["models"][0]["url"], MOCK["KUMO_MODEL_URL"])
        self.assertEqual([e["stage"] for e in events[:-1]], ["started", "working"])
        self.assertEqual(json.loads(fake.client.connect.await_args.args[0]),
                         {k: REQUEST[k] for k in ("action", "inputVersion", "instruction", "inputText")})
        options = fake.options
        self.assertFalse(Path(options.cwd).exists())
        self.assertEqual((options.tools, options.mcp_servers, options.setting_sources), ([], {}, []))
        self.assertFalse(options.persist_session)
        self.assertTrue((await options.can_use_tool("Bash", {}, None)).interrupt)

    async def test_rejects_failure_and_incomplete_results(self):
        for events in ([], [Exception("private")], [Result(result=" ")], [Result(result="<think>private")],
                       [Result(result="kumo-mock")], [Result(result="private", stop_reason="max_tokens")],
                       [Result(result="private", is_error=True)], [Result(result="private", errors=["error"])],
                       [Result(result="private", stop_reason="content_filter")],
                       [Assistant(content=[b"tool request"])], [Result(result="x" * LIMIT)]):
            fake = Fake()
            fake.responses = events
            self.assertEqual((await self.execute(fake))["error"], "sdk_error")

    async def test_usage_and_authentication_failure(self):
        fake = Fake()
        fake.responses = [Result(result="design", usage=SimpleNamespace(input_tokens=23, output_tokens=0))]
        self.assertEqual((await self.execute(fake))["usage"], {"inputTokens": 23, "outputTokens": 0})
        fake = Fake()
        fake.responses = [Result(result="design")]
        self.assertNotIn("usage", await self.execute(fake))
        fake = Fake()
        fake.responses = [Exception("401 private")]
        self.assertEqual((await self.execute(fake))["error"], "sdk_error")

    async def test_only_typed_model_rejections_are_classified(self):
        for message, expected in [('401 Authentication failed for custom model "fixture" private', "model_auth"),
                                  ("401 private", "sdk_error"), ("private 401 Authentication failed", "sdk_error")]:
            fake = Fake()
            fake.responses = [Fake.ExecutionError(message)]
            self.assertEqual((await self.execute(fake))["error"], expected)

    async def test_compatible_api_base_or_full_url(self):
        for suffix in ("", "/", "/chat/completions", "/chat/completions/"):
            fake = Fake()
            fake.responses = [Result(result="ok")]
            events = []
            with patch.dict(os.environ, {**MOCK, "KUMO_MODEL_URL": "http://127.0.0.1:9000/v1" + suffix}):
                await attempt(REQUEST, events.append, fake.load)
            self.assertEqual(validate_events(REQUEST, events)["output"], "ok")
            self.assertEqual(json.loads(fake.config)["models"][0]["url"], MOCK["KUMO_MODEL_URL"])

    async def test_missing_binary(self):
        events = []
        with patch.dict(os.environ, MOCK):
            await attempt(REQUEST, events.append, Mock(side_effect=FileNotFoundError))
        self.assertEqual(validate_events(REQUEST, events)["error"], "environment_unavailable")

    async def test_disabled_capabilities_never_load_the_cli(self):
        for fields in (dict(model="other"), dict(mcpTools=["kumo.read_policy"])):
            loader = Mock()
            events = []
            with patch.dict(os.environ, MOCK, clear=True):
                await attempt(REQUEST | fields, events.append, loader)
            self.assertEqual(validate_events(REQUEST, events)["type"], "failed")
            loader.assert_not_called()

    async def test_model_version_uses_the_pinned_endpoint_and_budget(self):
        for level in ("auto", "off", "low", "high", "max"):
            fake = Fake()
            fake.responses = [Result(result="ok")]
            config = dict(MOCK, KUMO_MODEL_REF="service", KUMO_MODEL_THINKING=level,
                          KUMO_MODEL_CONTEXT="131072", KUMO_MODEL_OUTPUT="4096", KUMO_MODEL_TOOLS="true")
            with patch.dict(os.environ, config, clear=True):
                events = []
                await attempt(REQUEST | {"model": "service"}, events.append, fake.load)
            self.assertEqual(events[-1]["type"], "result")
            model = json.loads(fake.config)["models"][0]
            self.assertEqual(model["id"], "fixture")
            self.assertEqual((model["maxInputTokens"], model["maxOutputTokens"]), (131072, 4096))
            self.assertFalse(model["supportsToolCall"])
            self.assertEqual(fake.options.effort, None if level in ("auto", "off") else level)
            if level == "off":
                self.assertEqual(fake.options.thinking, {"type": "disabled"})
            if level == "auto":
                self.assertIsNone(fake.options.thinking)

    async def test_invalid_service_options_stop_before_the_sdk(self):
        for config in ({"KUMO_MODEL_REF": "different"}, {"KUMO_MODEL_CONTEXT": "2000001"},
                       {"KUMO_MODEL_OUTPUT": "-1"}, {"KUMO_MODEL_THINKING": "unknown"},
                       {"KUMO_MODEL_TOOLS": "false"}, {"KUMO_MODEL_TOOLS": "other"}):
            loader, events = Mock(), []
            with patch.dict(os.environ, dict(MOCK, KUMO_MCP_TOOLS="kumo.read_policy", **config), clear=True):
                await attempt(REQUEST | {"model": "fixture", "mcpTools": ["kumo.read_policy"]}, events.append, loader)
            self.assertEqual(events[-1]["type"], "failed")
            loader.assert_not_called()

    async def test_both_wire_limits_count_utf8_bytes_including_newline(self):
        def at_limit(fields, name):
            remaining = LIMIT - len(encode(dict(fields, **{name: ""})))
            value = "文" * (remaining // 3) + "x" * (remaining % 3)
            return dict(fields, **{name: value})

        request = at_limit(REQUEST, "inputText")
        line = encode(request)
        self.assertEqual(len(line), LIMIT)
        with patch("codebuddy_runner.attempt", new_callable=AsyncMock) as run, patch("signal.signal"):
            with patch.object(sys, "stdin", SimpleNamespace(buffer=io.BytesIO(line))):
                await main(Mock())
            run.assert_awaited_once()
            with patch.object(sys, "stdin", SimpleNamespace(buffer=io.BytesIO(b" " + line))):
                with self.assertRaises(ValueError):
                    await main(Mock())
            run.assert_awaited_once()
        reply = at_limit({"type": "result"}, "output")
        self.assertEqual(len(encode(reply)), LIMIT)
        with self.assertRaises(ValueError):
            encode(dict(reply, output=reply["output"] + "文"))

    async def test_startup_failure_timeout_and_cancellation(self):
        fake = Fake()
        fake.client.connect.side_effect = RuntimeError("private")
        self.assertEqual((await self.execute(fake))["error"], "sdk_error")

        async def wait(*_):
            await asyncio.Event().wait()

        fake = Fake()
        fake.client.connect.side_effect = wait
        self.assertEqual((await self.execute(fake, timeout=0.05))["error"], "timeout")
        fake.client.interrupt.assert_awaited_once()
        fake = Fake()
        fake.client.connect.side_effect = asyncio.CancelledError
        self.assertEqual((await self.execute(fake))["type"], "cancelled")
        fake.client.interrupt.assert_awaited_once()

    async def test_config_rejected_before_import(self):
        loader = Mock()
        for config in ({}, {**MOCK, "KUMO_MOCK": "0", "KUMO_MODEL_KEY": "private"},
                       {**MOCK, "KUMO_MODEL_URL": "http://elsewhere.invalid/v1/chat/completions"},
                       {**MOCK, "KUMO_MODEL_URL": "https://127.0.0.1:9999/v1/chat/completions"}):
            events = []
            with patch.dict(os.environ, config, clear=True):
                await attempt(REQUEST, events.append, loader)
            self.assertEqual(validate_events(REQUEST, events)["error"], "sdk_error")
        loader.assert_not_called()

    def test_process_rejects_invalid_input_or_missing_config_without_loading_sdk(self):
        command = [sys.executable, "-I", "-B", "-u", str(Path(__file__).with_name("codebuddy_runner.py"))]
        env = {key: os.environ[key] for key in ("SYSTEMROOT", "WINDIR") if key in os.environ}
        line = json.dumps(REQUEST, ensure_ascii=False).encode() + b"\n"
        for raw in (line, line + line, b"invalid\n"):
            run = subprocess.run(command, env=env, input=raw, capture_output=True, timeout=10)
            self.assertEqual(run.stderr, b"")
            if raw == line:
                self.assertEqual(run.returncode, 0)
                events = [json.loads(item) for item in run.stdout.splitlines()]
                self.assertEqual(validate_events(REQUEST, events)["error"], "sdk_error")
            else:
                self.assertNotEqual(run.returncode, 0)
                self.assertEqual(run.stdout, b"")


def verify_models():
    """Opt-in integration check inside the network-disabled SDK image."""
    from threading import Thread
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
    from verify_codebuddy import Mock as Endpoint, ThreadingHTTPServer, check

    check(set(os.listdir("/sys/class/net")) == {"lo"}, "Use a network-disabled test container")
    with ThreadingHTTPServer(("127.0.0.1", 0), Endpoint) as http:
        Thread(target=http.serve_forever, daemon=True).start()
        for level in ("auto", "off", "low", "high", "max"):
            http.calls, http.authorized, http.reply = [], [], "fixture-ok"
            env = dict(HOME="/tmp", KUMO_MOCK="1", KUMO_MODEL_URL=f"http://127.0.0.1:{http.server_port}/v1",
                       KUMO_MODEL_REF="service", KUMO_MODEL_ID="fixture", KUMO_MODEL_THINKING=level,
                       KUMO_MODEL_CONTEXT="131072", KUMO_MODEL_OUTPUT="1234", KUMO_MODEL_TOOLS="true")
            request = dict(REQUEST, model="service")
            result = subprocess.run([sys.executable, "-I", "-B", "-u", "codebuddy_runner.py"],
                                    input=(json.dumps(request) + "\n").encode(), capture_output=True, env=env, timeout=85)
            events = [json.loads(line) for line in result.stdout.splitlines()]
            check(result.returncode == 0 and validate_events(request, events).get("output") == http.reply,
                  "CLI did not return the fixture reply")
            check(len(http.calls) == 1 and all(http.authorized), "Unexpected endpoint access")
            call = http.calls[0]
            check(call["model"] == "fixture" and call.get("max_tokens") == 1234, "Wrong model or output budget")
            check(call.get("reasoning_effort") == (None if level in ("auto", "off") else level), "Unexpected effort")
            check(not call.get("tools"), "Model capability must not grant an agent tools")
        http.shutdown()
    print("PASS: pinned model reference, output budget, effort and tool isolation via isolated SDK + CLI")


if __name__ == "__main__":
    if sys.argv[1:] == ["--verify-models"]:
        verify_models()
    else:
        unittest.main()
