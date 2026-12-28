"""One offline invocation of the v1 attempt protocol. No CLI or model."""
import json
import sys

request = json.loads(sys.stdin.buffer.readline())
if request["protocol"] != 1 or request["action"] != "invoke":
    raise ValueError("Invalid attempt")
result = {k: request[k] for k in ("protocol", "runId", "attemptId", "inputVersion")}
prefix = f"{request['role']} / {len(request.get('history', []))}\n"
result.update(type="result", output=prefix + request["instruction"])
sys.stdout.buffer.write(json.dumps(result).encode("utf-8") + b"\n")
