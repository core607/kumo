"""Exercise role changes via the running HTTP API with separate, disposable user sessions."""
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import secrets
import sys

from admin_http import request, login, ADMIN_PASSWORD, check, server, get


def verify(command, data):
    secret = secrets.token_urlsafe()
    with server(command, data) as demo:
        root = login(demo, ADMIN_PASSWORD)
        request(demo, "", 401)
        request(demo, "", 403, cookie=root, Authorization="Bearer example")

        def read(path, cookie=root, status=200):
            return request(demo, path, status, cookie=cookie)[0]

        def send(path, body, cookie=root, status=200):
            return request(demo, path, status, body, cookie)[0]

        role = send("/roles", dict(id="", name="环境维护", version=0,
                                    permissions=["environments.view", "environments.edit"]))
        account = dict(username="technician", name="运维", role=role["id"], department="研发", enabled=True)
        user = send("/users", dict(account, version=0, password=secret))
        check("password" not in user and "password" not in str(read("/users")), "Password exposed")
        op = login(demo, secret, username=account["username"])
        send("/audit/search", {}, op, 403)
        snapshot = read("", op)
        check(not snapshot["agents"] and not snapshot["runs"] and "capabilities" not in snapshot, "Unrelated records")
        for path in ["/users", "/roles", "/access", "/agents/analyst", "/runs/not/allowed"]:
            read(path, op, 403)
        for path in ["/roles", "/users", "/agents", "/cancel", "/runs", "/policy", "/access/test"]:
            send(path, {"version": 0}, op, 403)
        env = snapshot["environments"][0]
        update = dict(id=env["id"], name="受限环境", timeoutSeconds=env["timeoutSeconds"], version=env["version"])
        send("/environments", dict(update, id="forbidden", version=0), op, 403)
        send("/environments", update, op)
        check(read("/environments/default", op)["versions"][-1]["name"] == update["name"], "Edit missing")
        send("/roles/delete", dict(id=role["id"], version=role["version"]), status=409)
        role = send("/roles", dict(role, permissions=["environments.view"]))
        read("/auth/session", op, 401)
        op = login(demo, secret, username=account["username"])
        send("/environments", dict(update, version=env["version"]+1), op, 403)
        inactive = send("/users", dict(user, enabled=False))
        read("", op, 401)
        login(demo, secret, 401, account["username"])
        restored = send("/users", dict(inactive, enabled=True, role=""))
        login(demo, secret, 403, account["username"])
        send("/roles/delete", dict(id=role["id"], version=role["version"]))
        send("/users/delete", dict(username=user["username"], version=restored["version"]))
        events = send("/audit/search", dict(module="执行环境", actor=account["username"]))
        changed = next(e for e in events["items"] if e["status"] == 200)
        check(changed["before"]["version"] == "1" and changed["after"]["version"] == "2",
              "Environment change was not audited")
        check(any(e["status"] == 403 for e in events["items"]), "Missing rejected operation")
        check(all(secret not in p.read_text(encoding="utf-8") for p in (data / "audit").glob("*.json")),
              "Audit trail contained a plaintext password")
    with server(command, data) as demo:
        login(demo, secret, 401, account["username"])
        check(len(get(demo, "/api/kumo/users")["users"]) == 1, "Deleted user returned")
        events = request(demo, "/audit/search", 200, {"action": "停用"}, demo.admin_cookie)[0]
        check(any(e["actor"] == "admin" and e["target"] == "technician" for e in events["items"]),
              "Lost event after restart")
    print("PASS: role scoping, separate sessions, filtered snapshots, edit, immediate revocation and restart")


if __name__ == "__main__":
    for name in list(os.environ):
        if name.startswith("KUMO_"):
            del os.environ[name]
    with TemporaryDirectory() as temp:
        verify([*sys.argv[1:], "--provider", "python-probe", "--python", sys.executable], Path(temp))
