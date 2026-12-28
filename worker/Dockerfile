# syntax=docker/dockerfile:1
FROM python:3.12-slim-bookworm@sha256:632b142d1919e68b62ff253ce73cec78dc0ea7ae7809f096f50e36311ac3d0b2
RUN groupadd -g 10001 kumo && useradd --no-create-home -d /tmp -u 10001 -g kumo -s /usr/sbin/nologin kumo
WORKDIR /opt/kumo/worker
COPY requirements-sdk.txt ./
RUN python -m pip install --no-cache-dir --only-binary=:all: -r requirements-sdk.txt
COPY --chmod=0444 kumo_protocol.py codebuddy_runner.py probe.py channel.py ./
ENV HOME=/tmp PYTHONDONTWRITEBYTECODE=1 DISABLE_TELEMETRY=1 DISABLE_ERROR_REPORTING=1 DISABLE_AUTOUPDATER=1
USER 10001:10001
# Use the CLI resolved by the runtime, with no external network or account.
RUN --network=none python - <<'PY'
from codebuddy_runner import load_sdk
import re, subprocess
sdk, _, cli = load_sdk()
result = subprocess.run([cli, "--version"], capture_output=True, text=True, timeout=20, check=True)
version = re.search(r"\d+\.\d+\.\d+", result.stdout + result.stderr)
if not version or version[0] != "2.191.3":
    raise SystemExit("Unexpected CodeBuddy CLI version")
print("CodeBuddy SDK", sdk.__version__, "CLI", version[0])
PY
ENTRYPOINT ["python", "-I", "-B", "-u", "/opt/kumo/worker/channel.py"]
