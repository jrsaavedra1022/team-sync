"""Integration tests. Only Java runs the applications; Python 3 drives localhost checks."""

import hashlib
import json
import os
import re
import shutil
import socket
import ssl
import subprocess as sp
import tempfile
import time
import urllib.error as err
import urllib.request as u
from pathlib import Path

from lab_env import lab_env

base = Path(__file__).resolve().parents[1]
server = base / "server/build/libs/sync-server.jar"
client = base / "client/build/libs/team-sync.jar"
with socket.socket() as s:
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
url = f"http://127.0.0.1:{port}"
with tempfile.TemporaryDirectory() as folder:
    root = Path(folder)
    procs = {}
    ctx = None
    tls = os.environ.get("PILOT_TLS") == "1"
    if tls:
        url = f"https://127.0.0.1:{port}"
        store = str(root / "tls.p12")
        cert = str(root / "test.pem")
        sp.run(
            [
                "keytool",
                "-genkeypair",
                "-alias",
                "demo",
                "-keystore",
                store,
                "-storepass",
                "onlytest",
                "-keyalg",
                "EC",
                "-groupname",
                "secp256r1",
                "-validity",
                "1",
                "-dname",
                "CN=localhost",
                "-ext",
                "SAN=IP:127.0.0.1",
            ],
            check=True,
        )
        sp.run(
            [
                "keytool",
                "-exportcert",
                "-alias",
                "demo",
                "-keystore",
                store,
                "-storepass",
                "onlytest",
                "-file",
                cert,
                "-rfc",
            ],
            check=True,
        )
        trust = str(root / "trust.p12")
        sp.run(
            [
                "keytool",
                "-importcert",
                "-noprompt",
                "-alias",
                "demo",
                "-keystore",
                trust,
                "-storepass",
                "onlytest",
                "-file",
                cert,
            ],
            check=True,
        )
        ctx = ssl.create_default_context(cafile=cert)

    def env(i):
        opts = {"SYNC_MAX_FILE_MIB": "1"} if i == "C" else {}
        if tls:
            opts["JAVA_TOOL_OPTIONS"] = (
                f"-Djavax.net.ssl.trustStore={trust} -Djavax.net.ssl.trustStorePassword=onlytest"
            )
            if i == "server":
                opts.update(
                    SERVER_SSL_KEY_STORE=Path(store).as_uri(),
                    SERVER_SSL_KEY_STORE_PASSWORD="onlytest",
                    SERVER_SSL_ENABLED="true",
                )
        return dict(
            lab_env(),
            **opts,
            SYNC_SERVER_HOME=str(root / "server"),
            SYNC_CLIENT_HOME=str(root / i),
            SYNC_ADMIN_URL=url,
        )

    def launch(i):
        args = (
            [str(server), "--server.port=" + str(port), "--server.address=127.0.0.1"]
            if i == "server"
            else [str(client), "run"]
        )
        procs[i] = sp.Popen(
            [
                "java",
                "-Xms12m",
                "-Xmx64m",
                "-XX:+UseSerialGC",
                "-XX:TieredStopAtLevel=1",
                "-jar",
                *args,
            ],
            cwd=root,
            env=env(i),
            stdout=open(root / (i + ".log"), "a"),
            stderr=sp.STDOUT,
        )

    def stop(i):
        p = procs.pop(i)
        p.terminate()
        try:
            p.wait(timeout=6)
        except sp.TimeoutExpired:
            p.kill()
            p.wait()

    def wait(label, f, timeout=45):
        start = time.time()
        while time.time() - start < timeout:
            for i, p in procs.items():
                if p.poll() != None:
                    raise RuntimeError("Proceso detenido " + i)
            try:
                if f():
                    print("OK", label, round(time.time() - start, 1))
                    return
            except (OSError, ValueError, KeyError):
                pass
            time.sleep(0.25)
        raise TimeoutError(label)

    def api(path, method="GET", body=None):
        token = (root / "server/admin.key").read_text().strip()
        req = u.Request(
            url + "/v1/" + path,
            method=method,
            headers={
                "Authorization": "Bearer " + token,
                "Content-Type": "application/json",
            },
            data=None if body is None else json.dumps(body).encode(),
        )
        return json.loads(u.urlopen(req, timeout=3, context=ctx).read() or "null")

    def path(i):
        return root / ("files-" + i) / "Carpeta" / "prueba.txt"

    def join(i, group):
        code = api("invites?group=" + group, "POST")["code"]
        dest = path(i).parents[1]
        r = sp.run(
            [
                "java",
                "-Xmx64m",
                "-XX:+UseSerialGC",
                "-XX:TieredStopAtLevel=1",
                "-jar",
                str(client),
                "join",
            ],
            input=f"{url}\n{i}\n{dest}\n{code}\n",
            text=True,
            env=env(i),
            capture_output=True,
            cwd=root,
        )
        if r.returncode:
            raise RuntimeError(r.stderr[-800:])
        info = next(d for d in api("devices") if d["name"] == i)
        assert not info["approved"] and info["id"] in r.stdout
        profile = json.loads((root / i / "client.json").read_text())
        try:
            api(
                "join",
                "POST",
                dict(
                    code=code,
                    publicKey=profile["publicKey"],
                    tokenHash="0" * 64,
                    name=i,
                ),
            )
        except err.HTTPError as e:
            assert e.code == 403
        else:
            raise AssertionError("reutilización del código")
        api("devices/" + info["id"] + "/approve", "POST")
        launch(i)
        return info["id"]

    def online(n):
        return sum(d["online"] for d in api("devices")) == n

    try:
        launch("server")
        wait("REST", lambda: api("devices") == [])
        a = join("A", "demo")
        b = join("B", "demo")
        if os.getenv("PILOT_LARGE") == "1":
            wait("dos equipos conectados", lambda: online(2))
            size = 100 * 1024 * 1024
            if shutil.disk_usage(root).free < 550 * 1024 * 1024:
                raise RuntimeError("Espacio insuficiente para el ensayo de 100 MiB")
            source = path("A").with_name("large.bin")
            target = path("B").with_name("large.bin")
            source.parent.mkdir()
            pending = source.with_suffix(".tmp")
            with pending.open("wb") as out:
                for _ in range(100):
                    out.write(os.urandom(1024 * 1024))
            with pending.open("rb") as inp:
                digest = hashlib.file_digest(inp, "sha256").hexdigest()
            pending.rename(source)
            part = root / "B" / "partial" / (digest + ".part")
            deadline = time.monotonic() + 60
            while time.monotonic() < deadline:
                if part.exists() and part.stat().st_size >= 2 * 1024 * 1024:
                    procs["server"].kill()
                    stop("server")
                    break
                time.sleep(0.005)
            else:
                raise TimeoutError("sin bloques recibidos")
            time.sleep(1)
            stored = part.stat().st_size
            assert 0 < stored < size and not target.exists()
            print("Interrupción real del relé. Bytes locales:", stored)
            launch("server")
            wait("conexión tras corte", lambda: online(2), 60)
            wait("publicación de 100 MiB", lambda: target.exists(), 150)
            assert target.stat().st_size == size
            with target.open("rb") as inp:
                assert hashlib.file_digest(inp, "sha256").hexdigest() == digest
            assert not part.exists() and not part.with_suffix(".sha256").exists()
            offsets = re.findall(
                r"Resuming .* from byte (\d+)", (root / "B.log").read_text()
            )
            assert offsets and int(offsets[0]) == stored, offsets
            status = lambda: json.loads((root / "B/status.json").read_text())
            wait(
                "400 bloques sin duplicados",
                lambda: (
                    status()["blocksReceived"] == 400
                    and status()["resumedBytes"] == stored
                ),
            )
            assert not (root / "server" / "objects").exists()
            print("OK SHA-256 final, offset", offsets[0], "y heap de 64 MiB")
            raise SystemExit(0)
        d = join("D", "aislado")
        wait("altas, permisos y códigos de un solo uso", lambda: online(3))
        wait(
            "contadores",
            lambda: all(d["lastReport"] is not None for d in api("devices")),
        )
        ls = sp.check_output(
            [
                "java",
                "-Xmx64m",
                "-XX:+UseSerialGC",
                "-XX:TieredStopAtLevel=1",
                "-jar",
                str(server),
                "list",
            ],
            env=env("server"),
            text=True,
        )
        assert a in ls
        path("A").parent.mkdir()
        path("A").write_text("contenido-privado-demo")
        wait("A a B", lambda: path("B").read_text() == "contenido-privado-demo")
        assert not path("D").exists()
        for item in (root / "server").rglob("*"):
            # Windows denies reads on the server's exclusive process lock.
            if item == root / "server" / ".lock":
                assert item.is_file() and item.stat().st_size == 0
                continue
            if item.is_file():
                data = item.read_bytes()
                assert (
                    b"prueba.txt" not in data and b"contenido-privado-demo" not in data
                )
        print(
            "OK sin contenido ni rutas en el registro",
            sorted(x.name for x in (root / "server").iterdir()),
        )
        path("B").write_text("desde B")
        wait("B a A", lambda: path("A").read_text() == "desde B")
        stop("A")
        c = join("C", "demo")
        wait("B a C con A apagado", lambda: path("C").read_text() == "desde B")
        big = os.urandom(1048576)
        path("B").with_name("test.bin").write_bytes(big)
        wait(
            "1 MiB íntegro", lambda: path("C").with_name("test.bin").read_bytes() == big
        )
        path("B").with_name("test.bin").unlink()
        wait("borrado en C", lambda: not path("C").with_name("test.bin").exists())
        over = path("B").with_name("over.bin")
        over.write_bytes(big + b"x")

        def skipped():
            return (
                "Carpeta/over.bin"
                in json.loads((root / "C/status.json").read_text())["skippedRemote"]
            )

        wait("límite de recepción configurable", skipped)
        assert not path("C").with_name("over.bin").exists()
        over.write_bytes(b"small")
        wait(
            "nueva versión bajo el límite",
            lambda: path("C").with_name("over.bin").read_bytes() == b"small",
        )
        path("C").with_name("oversized.dat").write_bytes(big + b"x")
        wait(
            "límite de envío configurable",
            lambda: (
                "Carpeta/oversized.dat"
                in json.loads((root / "C/status.json").read_text())["skippedLocal"]
            ),
        )
        assert not path("B").with_name("oversized.dat").exists()
        assert not json.loads((root / "C/status.json").read_text())["progress"]["inSync"]
        stop("B")
        stop("C")
        path("B").write_text("ramaB")
        path("C").write_text("ramaC")
        launch("B")
        launch("C")
        wait(
            "conflicto conserva dos versiones",
            lambda: (
                all(
                    {path(i).read_text()}
                    | {
                        p.read_text()
                        for p in path(i).parent.glob(path(i).stem + ".sync-conflict-*")
                    }
                    == {"ramaB", "ramaC"}
                    for i in "BC"
                )
                and path("C").read_text() == path("B").read_text()
            ),
        )
        stop("server")
        launch("server")
        wait("reconexión y registro persistente", lambda: online(3))
        path("C").write_text("resuelta")
        wait("edición tras conflicto", lambda: path("B").read_text() == "resuelta")
        launch("A")
        wait("reincorporación de A", lambda: path("A").read_text() == "resuelta")
        assert not path("D").exists()
        print("OK separación grupos")
        api("devices/" + b, "DELETE")
        procs["B"].wait(timeout=15)
        stop("B")
        assert all(x["id"] != b for x in api("devices"))
        print("OK revocación")
    except Exception:
        for f in root.glob("*.log"):
            print(f.name, f.read_text()[-1100:])
        raise
    finally:
        for i in list(procs):
            stop(i)
