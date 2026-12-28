"""Disposable console clients for the Java integration checks."""
from contextlib import contextmanager
from http.client import HTTPConnection
from unittest.mock import patch
import json
import os
import secrets

from verify_handoff import check, server as demo_server

ADMIN_PASSWORD = secrets.token_urlsafe()
ROOT = "/api/kumo"


def request(demo, path, status, payload=None, cookie=None, **extra):
    conn = HTTPConnection("127.0.0.1", demo.port, timeout=6)
    try:
        headers = {"Content-Type": "application/json", **extra}
        if cookie:
            headers["Cookie"] = cookie
        conn.request("GET" if payload is None else "POST", "/api/kumo" + path,
                     json.dumps(payload).encode() if payload is not None else None, headers)
        res = conn.getresponse()
        data = json.loads(res.read())
        check(res.status == status, f"{path} expected {status}, got {res.status}")
        return data, res.getheader("Set-Cookie")
    finally:
        conn.close()


def login(demo, password, expected=200, username="admin"):
    body, header = request(demo, "/auth/login", expected, dict(username=username, password=password))
    if expected == 200:
        check(body["username"] == username and password not in json.dumps(body), "Incorrect principal")
        check(header and all(v in header for v in ("HttpOnly", "SameSite=Strict", "Path=/api/kumo")), "Cookie scope")
        return header.split(";", 1)[0]
    check(not header, "Unexpected session")


@contextmanager
def server(command, data):
    with patch.dict(os.environ, KUMO_ADMIN_PASSWORD=ADMIN_PASSWORD), demo_server(command, data) as demo:
        session = login(demo, ADMIN_PASSWORD)
        demo.admin_cookie = session
        yield demo


def get(demo, path):
    return request(demo, path.removeprefix(ROOT), 200, cookie=demo.admin_cookie)[0]


def post(demo, path, payload, expected=200):
    return request(demo, path, expected, payload, demo.admin_cookie)[0]
