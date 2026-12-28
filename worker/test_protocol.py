import json
from pathlib import Path
import unittest

from kumo_protocol import event, parse_request, validate_events

EXAMPLES = Path(__file__).resolve().parents[1] / "protocol/examples.json"
CASES = json.loads(EXAMPLES.read_text(encoding="utf-8"))


class ProtocolTest(unittest.TestCase):
    def test_managed_role(self):
        req = dict(protocol=1, runId="r", attemptId="a", role="writer", action="invoke",
                   instruction="写一段短文", guidance="简练。", inputVersion=0)
        self.assertEqual(parse_request(json.dumps(req)), req)
        for extra in ({"role": "../bad"}, {"inputText": "stray"}, {"feedback": ""}, {"guidance": 4},
                      {"guidance": "a" * 2001}, {"inputVersion": 1}, {"instruction": " "}):
            with self.assertRaises(ValueError):
                parse_request(json.dumps(req | extra))

    def test_shared_examples(self):
        for case in CASES:
            with self.subTest(case=case["name"]):
                line = json.dumps(case["request"], ensure_ascii=False) + "\n"
                request = parse_request(line.encode())
                self.assertEqual(request, case["request"])
                if case["expected"] == "invalid":
                    with self.assertRaises(ValueError):
                        validate_events(request, case["events"])
                else:
                    result = validate_events(request, case["events"])
                    self.assertEqual(result["type"], case["expected"])

    def test_design_envelope(self):
        design = CASES[0]["request"]
        for changes in ({"history": []}, {"feedback": ""}, {"role": "analyst"}, {"inputText": "\t"},
                        {"inputVersion": True}, {"protocol": 1.0}, {"inputVersion": 0}, {"extra": 0}):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                parse_request(json.dumps(design | changes))
        line = json.dumps(design)
        for invalid in (line + "\n\n", line[:-1] + ', "protocol": 1}', b"\xff"):
            with self.assertRaises(ValueError):
                parse_request(invalid)

    def test_only_supported_capability_fields_cross_the_boundary(self):
        payload = dict(CASES[0]["request"], model="main", skillText="review", mcpTools=["kumo.read_policy"])
        self.assertEqual(parse_request(json.dumps(payload)), payload)
        for fields in (dict(model="--other"), dict(skillText="x" * 34001), dict(mcpTools=["kumo.read_policy", "shell"]),
                       dict(mcpTools={"http": "forbidden"}), dict(mcpTools=[]), dict(command="forbidden")):
            with self.subTest(fields=list(fields)), self.assertRaises(ValueError):
                parse_request(json.dumps(payload | fields))

    def test_result_usage(self):
        req = CASES[0]["request"]
        self.assertNotIn("usage", event(req, "result", output="ok"))
        usage = {"inputTokens": 0, "outputTokens": 3}
        self.assertEqual(event(req, "result", output="ok", usage=usage)["usage"], usage)
        for invalid in (usage | {"inputTokens": 0.0}, usage | {"outputTokens": "3"}, []):
            with self.assertRaises(ValueError):
                event(req, "result", output="ok", usage=invalid)

    def test_correlated_events(self):
        req = CASES[0]["request"]
        progress = event(req, "progress", stage="working")
        result = event(req, "result", output="200")
        self.assertEqual(validate_events(req, [progress, result]), result)
        for changes in ({"runId": "wrong"}, {"inputVersion": 2.0}, {"protocol": True},
                        {"type": "unknown"}, {"output": " "}, {"output": None}):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                validate_events(req, [result | changes])
        for events in ([], [progress], [result, progress]):
            with self.assertRaises(ValueError):
                validate_events(req, events)
        with self.assertRaises(ValueError):
            event(req, "failed", error="raw diagnostic")
        with self.assertRaises(ValueError):
            event(req, "cancelled", output="late")
