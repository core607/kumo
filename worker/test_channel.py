import json
import os
import unittest
from unittest.mock import patch

import channel
from kumo_protocol import parse_request


class ChannelTest(unittest.TestCase):
    def test_runtime_settings_only_reach_child_environment(self):
        attempt = dict(protocol=1, runId="r", attemptId="a", role="writer", action="invoke",
                       inputVersion=0, instruction="用例")
        legacy = json.dumps(attempt).encode() + b"\n"
        self.assertEqual(channel.unpack(legacy), (legacy, None))
        with patch.dict(os.environ, {"KUMO_PROVIDER": "custom"}, clear=True):
            settings = {"KUMO_MODEL_KEY": "fixture", "KUMO_MCP_CONFIG": "{}"}
            request, env = channel.unpack(json.dumps(dict(attempt=attempt, kumoEnvironment=settings)))
            self.assertEqual(parse_request(request), attempt)
            self.assertNotIn(b"fixture", request)
            self.assertNotIn("KUMO_MODEL_KEY", os.environ)
            self.assertEqual(env, {**os.environ, **settings})

    def test_no_executable_or_arbitrary_variable_override(self):
        for invalid in ({"PATH": "."}, {"KUMO_PROVIDER": "codebuddy"}, {"KUMO_MODEL_ID": 1}):
            with self.assertRaises(ValueError):
                channel.unpack(json.dumps(dict(attempt={}, kumoEnvironment=invalid)))
