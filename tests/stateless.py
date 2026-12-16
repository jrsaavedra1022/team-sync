"""Servidor sin estado: archivo de configuración, usuarios con contraseña, reinicio con disco
vacío, límite de equipos por usuario y revocación en caliente. Solo Java ejecuta las aplicaciones."""

import hashlib
import json
import re
import socket
import subprocess as sp
import tempfile
import time
import urllib.error as err
import urllib.request as u
from pathlib import Path

from lab_env import lab_env

base = Path(__file__).resolve().parents[1]
server = base / "server/build/libs/sync-server.jar"
client = base / "client/build/libs/sync-client.jar"
JAVA = ["java", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Xmx96m", "-jar"]
with socket.socket() as s:
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
url = f"http://127.0.0.1:{port}"


def user(name, password):
    salt = bytes(range(16))
    digest = hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 600000)
    return {"user": name, "passwordHash": salt.hex() + ":" + digest.hex()}


def wait(condition, seconds, what):
    end = time.time() + seconds
    while time.time() < end:
        if condition():
            return
        time.sleep(0.4)
    raise SystemExit("FALLO: " + what)


with tempfile.TemporaryDirectory() as folder:
    root = Path(folder)
    cfg = root / "config.json"
    ana, luis = user("ana", "clave-ana-123456"), user("luis", "clave-luis-123456")

    def write_config(users):
        cfg.write_text(json.dumps({
            "secret": "k" * 48,
            "maxDevicesPerUser": 1,
            "groups": [{"name": "Proyecto", "users": users}],
        }))

    procs = []

    def start_server(name):
        home = root / name
        log = root / (name + ".log")
        env = {**lab_env(), "SYNC_CONFIG": str(cfg), "SYNC_SERVER_HOME": str(home)}
        p = sp.Popen(
            JAVA + [str(server), "--server.address=127.0.0.1", f"--server.port={port}"],
            env=env, stdout=open(log, "w"), stderr=sp.STDOUT)
        procs.append(p)
        wait(lambda: log.exists() and "Servidor activo" in log.read_text(), 40, "el servidor no arrancó")
        assert "sin estado" in log.read_text()
        return p, home

    def join(i, name, password):
        env = {**lab_env(), "SYNC_CLIENT_HOME": str(root / f"perfil-{i}")}
        # URL, equipo, carpeta, código vacío, usuario, contraseña
        stdin = "\n".join([url, i, str(root / i), "", name, password]) + "\n"
        return sp.run(JAVA + [str(client), "join"], input=stdin, text=True, env=env,
                      capture_output=True, timeout=60)

    def run(i, mode="run"):
        env = {**lab_env(), "SYNC_CLIENT_HOME": str(root / f"perfil-{i}")}
        log = root / (i + ".log")
        p = sp.Popen(JAVA + [str(client), mode], env=env, stdout=open(log, "w"), stderr=sp.STDOUT)
        procs.append(p)
        return p

    def has(path, text):
        return path.exists() and text in path.read_text()

    try:
        write_config([ana, luis])
        srv, home = start_server("h1")
        assert not (home / "registry.json").exists()

        bad = join("X", "ana", "equivocada-123456")
        assert bad.returncode != 0 and "rechazada" in bad.stdout + bad.stderr, "contraseña mala aceptada"
        for i, who, pw in (("A", "ana", "clave-ana-123456"), ("B", "luis", "clave-luis-123456")):
            out = join(i, who, pw)
            assert out.returncode == 0 and "vinculado" in out.stdout, out.stdout + out.stderr
        a, b = run("A", "web"), run("B")
        wait(lambda: has(root / "A.log", "http://127.0.0.1:"), 30, "el panel de A no arrancó")
        panel, panel_key = re.search(r"(http://127\.0\.0\.1:\d+)/#(\S+)", (root / "A.log").read_text()).groups()

        def control(action):
            req = u.Request(f"{panel}/api/{action}", b"{}", method="POST", headers={
                "Authorization": "Bearer " + panel_key, "Content-Type": "application/json"})
            try:
                return u.urlopen(req, timeout=10).status
            except err.HTTPError as e:
                return e.code

        def panel_status():
            req = u.Request(f"{panel}/api/status", headers={"Authorization": "Bearer " + panel_key})
            return json.load(u.urlopen(req, timeout=10))
        (root / "A/uno.txt").write_text("uno")
        wait(lambda: has(root / "B/uno.txt", "uno"), 60, "A -> B")
        (root / "B/dos.txt").write_text("dos")
        wait(lambda: has(root / "A/dos.txt", "dos"), 60, "B -> A")
        print("OK  alta con contraseña y sincronización")
        assert not (home / "registry.json").exists(), "el servidor guardó un registro"

        srv.terminate(); srv.wait(); time.sleep(2)
        start_server("h2")  # directorio vacío: solo existe el archivo de configuración
        (root / "A/tres.txt").write_text("tres")
        wait(lambda: has(root / "B/tres.txt", "tres"), 90, "sincronización tras reiniciar con disco vacío")
        assert a.poll() is None and b.poll() is None, "un cliente murió tras el reinicio"
        print("OK  reinicio con disco vacío sin repetir altas")

        assert control("sync") == 200, "sincronizar ahora falló"
        assert control("pause") == 200
        wait(lambda: panel_status().get("paused") and panel_status()["status"]["state"] == "Pausado", 15, "no quedó en pausa")
        assert control("sync") == 400, "sincronizar ahora debe rechazarse en pausa"
        (root / "A/pausa.txt").write_text("pausa")
        time.sleep(8)
        assert not (root / "B/pausa.txt").exists(), "se sincronizó estando en pausa"
        assert control("resume") == 200
        wait(lambda: has(root / "B/pausa.txt", "pausa"), 60, "no se reanudó la sincronización")
        (root / "A/ahora.txt").write_text("ahora")
        assert control("sync") == 200
        wait(lambda: has(root / "B/ahora.txt", "ahora"), 30, "sincronizar ahora no entregó el archivo")
        print("OK  pausar, reanudar y sincronizar ahora desde el panel")

        out = join("A2", "ana", "clave-ana-123456")
        assert out.returncode == 0, out.stdout + out.stderr
        a2 = run("A2")
        (root / "A2/solo.txt").write_text("a2")
        time.sleep(15)
        assert not (root / "B/solo.txt").exists(), "el segundo equipo superó el límite"
        a2.terminate()
        print("OK  límite de equipos simultáneos por usuario")

        write_config([ana])  # revoca a luis sin reiniciar el servidor
        wait(lambda: b.poll() is not None, 45, "luis no fue revocado")
        assert a.poll() is None
        (root / "A/cuatro.txt").write_text("cuatro")
        time.sleep(8)
        assert not (root / "B/cuatro.txt").exists(), "luis siguió recibiendo"
        print("OK  revocación en caliente editando el archivo")
    finally:
        for p in procs:
            if p.poll() is None:
                p.terminate()
        for p in procs:
            try:
                p.wait(10)
            except sp.TimeoutExpired:
                p.kill()
