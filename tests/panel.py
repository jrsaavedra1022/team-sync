"""Exercise the local dashboard through its HTTP contract in an isolated profile."""
import hashlib
import json
import os
import re
import socket
import subprocess
import tempfile
import time
import urllib.request as http
from pathlib import Path

from lab_env import lab_env
from urllib.error import HTTPError

base = Path(__file__).resolve().parents[1]
java = ["java", "-XX:TieredStopAtLevel=1", "-Xmx64m", "-jar"]
with tempfile.TemporaryDirectory() as tmp:
    root = Path(tmp)
    secret = root / "admin.key"
    secret.write_text(os.urandom(16).hex())
    password = os.urandom(16).hex()
    salt = os.urandom(16)
    verifier = salt.hex() + ":" + hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 600000).hex()
    env = dict(
        lab_env(),
        SYNC_WEB_USER="operator",
        SYNC_WEB_PASSWORD_HASH=verifier,
        SYNC_ADMIN_FILE=str(secret),
        SYNC_SERVER_HOME=str(root / "server"),
        SYNC_CLIENT_HOME=str(root / "client"),
    )
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        url = "http://127.0.0.1:" + str(sock.getsockname()[1])
    relay = subprocess.Popen(java + [base / "server/build/libs/sync-server.jar",
                             "--server.port=" + url.split(":")[-1]], env=env)
    client = subprocess.Popen(java + [base / "client/build/libs/sync-client.jar", "web"],
                              stdout=subprocess.PIPE, text=True, env=env)

    def call(path, token, body=None, origin=None):
        headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
        if origin:
            headers["Origin"] = origin
        data = json.dumps(body).encode() if body is not None else None
        with http.urlopen(http.Request(path, data, headers), timeout=4) as res:
            return json.load(res)

    try:
        link = next(line for line in client.stdout if "local panel" in line)
        ui, key = re.search(r"(http://127.0.0.1:\d+)/#(\S+)", link).groups()
        for path in ["/", "/ui.js", "/ui.css"]:
            assert http.urlopen(ui + path).status == 200
        for token, origin in [("invalid", None), (key, "https://example.org")]:
            try:
                call(ui + "/api/status", token, origin=origin)
                raise AssertionError("Unauthorized dashboard access")
            except HTTPError as e:
                assert e.code == 403
        policy = dict(partialHours=24, cacheHours=3, intervalMinutes=5)
        call(ui + "/api/retention", key, policy, ui)
        assert json.loads((root / "client/retention.json").read_text()) == policy
        for _ in range(50):
            try:
                code = call(url + "/v1/invites?group=Test", secret.read_text(), {})["code"]
                break
            except OSError:
                time.sleep(.2)
        call(ui + "/api/join", key, dict(server=url, name="Lab", folder=str(root / "files"),
                                         code=code, consent=True), ui)
        state = call(ui + "/api/status", key)
        assert state["retention"] == policy
        assert state["device"]["name"] == "Lab"
        assert "token" not in str(state) and "secret" not in str(state)
        assert not (root / "server/admin.key").exists()
        assert call(url + "/v1/devices", secret.read_text())[0]["id"] == state["device"]["id"]
        for asset in ["/", "/admin.css", "/admin.js"]:
            with http.urlopen(url + asset) as res:
                assert res.status == 200 and res.headers["Cache-Control"] == "no-store"
        try:
            call(url + "/v1/session", "", dict(username="operator", password="incorrect"))
            raise AssertionError("Login should have failed")
        except HTTPError as e:
            assert e.code == 401
        session = call(url + "/v1/session", "", dict(username="operator", password=password))["token"]
        assert session != secret.read_text()
        assert call(url + "/v1/devices", session)[0]["name"] == "Lab"
        assert call(url + "/v1/invites?group=Test", session, {})["code"]
        logout = http.Request(url + "/v1/session", method="DELETE",
                              headers={"Authorization": "Bearer " + session})
        assert http.urlopen(logout).status == 200
        try:
            call(url + "/v1/devices", session)
            raise AssertionError("Closed session accepted")
        except HTTPError as e:
            assert e.code == 401
        print("OK web admin, login, invitations and logout")
        print("OK dashboard, origin, local key, policy, enrollment and external admin secret")
    finally:
        for p in [client, relay]:
            p.terminate()
            p.wait(timeout=10)
