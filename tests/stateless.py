"""Servidor sin estado: archivo de configuración, usuarios con contraseña, reinicio con disco
vacío, límite de equipos por usuario y revocación en caliente. Solo Java ejecuta las aplicaciones."""

import hashlib
import json
import os
import re
import shutil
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
client = base / "client/build/libs/team-sync.jar"
JAVA = ["java", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Xmx96m", "-jar"]
with socket.socket() as s:
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
url = f"http://127.0.0.1:{port}"


def user(name, password):
    salt = bytes(range(16))
    digest = hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 600000)
    return {"user": name, "passwordHash": salt.hex() + ":" + digest.hex()}


LOGS = []


def wait(condition, seconds, what):
    end = time.time() + seconds
    while time.time() < end:
        if condition():
            return
        time.sleep(0.4)
    for log in LOGS:
        print("---", log.name, log.read_text(errors="replace")[-1500:])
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
        env = {**lab_env(), "SYNC_CONFIG": str(cfg), "SYNC_SERVER_HOME": str(home), "SYNC_ACTIVITY_LOG": "true"}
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
        LOGS.append(log)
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
        assert bad.returncode != 0 and "rejected" in bad.stdout + bad.stderr, "contraseña mala aceptada"
        for i, who, pw in (("A", "ana", "clave-ana-123456"), ("B", "luis", "clave-luis-123456")):
            out = join(i, who, pw)
            assert out.returncode == 0 and "linked" in out.stdout, out.stdout + out.stderr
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
            try:
                return json.load(u.urlopen(req, timeout=10))
            except ConnectionError:  # corte suelto del panel: se pide otra vez
                time.sleep(1)
                return json.load(u.urlopen(req, timeout=10))
        (root / "A/uno.txt").write_text("uno")
        wait(lambda: has(root / "B/uno.txt", "uno"), 60, "A -> B")
        (root / "B/dos.txt").write_text("dos")
        wait(lambda: has(root / "A/dos.txt", "dos"), 60, "B -> A")
        print("OK  alta con contraseña y sincronización")

        (root / "A/registro").mkdir()
        (root / "A/registro/hoja.txt").write_text("v1")
        wait(lambda: has(root / "B/registro/hoja.txt", "v1"), 60, "registro: crear")
        (root / "A/registro/hoja.txt").write_text("v2")
        wait(lambda: has(root / "B/registro/hoja.txt", "v2"), 60, "registro: cambiar")
        (root / "A/registro/hoja.txt").unlink()
        (root / "A/registro").rmdir()
        wait(lambda: not (root / "B/registro").exists(), 60, "registro: borrar")

        def activity():
            lines = []
            for f in root.glob("*.log"):
                lines += [json.loads(x) for x in f.read_text(errors="replace").splitlines() if x.startswith('{"event":"activity"')]
            return [(x["user"], x["action"], x["type"], x["folder"], x["path"]) for x in lines if x["path"].startswith("registro")]
        expected = [("ana", "create", "folder", "registro", "registro"),
                    ("ana", "create", "file", "registro", "registro/hoja.txt"),
                    ("ana", "update", "file", "registro", "registro/hoja.txt"),
                    ("ana", "delete", "file", "registro", "registro/hoja.txt"),
                    ("ana", "delete", "folder", "registro", "registro")]
        wait(lambda: sorted(activity()) == sorted(expected), 30, "registro de actividad: " + str(activity()))
        print("OK  registro de actividad: una línea por acción, solo de quien la hizo")

        (root / "A/vacia/dentro").mkdir(parents=True)
        wait(lambda: (root / "B/vacia/dentro").is_dir(), 60, "la carpeta vacía no llegó a B")
        (root / "B/de-b").mkdir()
        wait(lambda: (root / "A/de-b").is_dir(), 60, "la carpeta vacía no llegó a A")
        (root / "A/vacia/dentro/nota.txt").write_text("nota")
        wait(lambda: has(root / "B/vacia/dentro/nota.txt", "nota"), 60, "archivo dentro de la carpeta")
        shutil.rmtree(root / "A/vacia")
        wait(lambda: not (root / "B/vacia").exists(), 90, "el borrado de la carpeta no llegó a B")
        time.sleep(20)  # otro intercambio completo: no debe reaparecer
        assert not (root / "A/vacia").exists() and not (root / "B/vacia").exists(), "la carpeta reapareció"
        (root / "A/de-b").rmdir()
        (root / "A/de-b").write_text("ahora es un archivo")
        wait(lambda: (root / "B/de-b").is_file() and has(root / "B/de-b", "archivo"), 90, "carpeta convertida en archivo")
        (root / "A/de-b").unlink()
        (root / "A/de-b").mkdir()
        wait(lambda: (root / "B/de-b").is_dir(), 90, "archivo convertido en carpeta")
        (root / "A/viejo/sub/hueca").mkdir(parents=True)
        (root / "A/viejo/sub/dato.txt").write_text("dato")
        wait(lambda: has(root / "B/viejo/sub/dato.txt", "dato") and (root / "B/viejo/sub/hueca").is_dir(), 90, "árbol a B")
        time.sleep(3)  # con las subcarpetas ya vigiladas
        (root / "A/viejo").rename(root / "A/nuevo")
        wait(lambda: has(root / "B/nuevo/sub/dato.txt", "dato") and (root / "B/nuevo/sub/hueca").is_dir(), 90, "renombrado: falta el nombre nuevo")
        wait(lambda: not (root / "B/viejo").exists(), 90, "renombrado: quedó el nombre viejo")
        (root / "B/nuevo").rename(root / "B/final")
        wait(lambda: (root / "A/final/sub/hueca").is_dir() and not (root / "A/nuevo").exists(), 90, "renombrado desde B")
        wait(lambda: has(root / "A/final/sub/dato.txt", "dato"), 90, "falta el archivo antes de borrar")
        time.sleep(3)
        shutil.rmtree(root / "A/final")
        wait(lambda: not (root / "B/final").exists(), 90, "borrado de carpeta con contenido")
        (root / "A/externa/interna/fondo").mkdir(parents=True)
        (root / "A/externa/interna/dato.txt").write_text("hondo")
        (root / "A/destino").mkdir()
        wait(lambda: has(root / "B/externa/interna/dato.txt", "hondo") and (root / "B/destino").is_dir(), 90, "árbol a mover")
        time.sleep(3)
        (root / "A/externa").rename(root / "A/destino/externa")
        wait(lambda: has(root / "B/destino/externa/interna/dato.txt", "hondo") and (root / "B/destino/externa/interna/fondo").is_dir(), 90, "mover dentro de otra carpeta")
        wait(lambda: not (root / "B/externa").exists(), 90, "mover: quedó la carpeta de origen")
        (root / "B/destino/externa").rename(root / "B/externa")
        wait(lambda: (root / "A/externa/interna/fondo").is_dir() and not (root / "A/destino/externa").exists(), 90, "sacar desde B")
        (root / "A/lleno/sub").mkdir(parents=True)
        (root / "A/lleno/sub/dato.txt").write_text("dato")
        wait(lambda: has(root / "B/lleno/sub/dato.txt", "dato"), 90, "árbol con archivos")
        (root / "B/lleno/sub/.oculto").write_text("solo en B")
        (root / "B/lleno/sub/basura.tmp").write_text("solo en B")
        time.sleep(3)
        shutil.rmtree(root / "A/lleno")
        wait(lambda: not (root / "B/lleno").exists(), 90, "borrar con contenido que no se sincroniza")
        time.sleep(20)
        assert not (root / "A/lleno").exists() and not (root / "B/lleno").exists(), "la carpeta reapareció"
        assert list((root / "perfil-B/deleted").rglob(".oculto")), "falta en la papelera"
        assert list((root / "perfil-B/deleted").rglob("dato.txt")), "lo borrado no quedó en la papelera"

        for name in (".env", "clave.pem", "node_modules/paquete.js", "a.tmp"):
            (root / "A" / name).parent.mkdir(exist_ok=True)
            (root / "A" / name).write_text("x")
            wait(lambda: has(root / "B" / name, "x"), 60, "sin restricciones: " + name)
        (root / "A/caso.txt").write_text("caso")
        wait(lambda: has(root / "B/caso.txt", "caso"), 60, "caso")
        (root / "A/caso.txt").rename(root / "A/Caso.txt")
        wait(lambda: "Caso.txt" in [p.name for p in (root / "B").iterdir()], 90, "cambiar solo mayúsculas")
        time.sleep(20)
        assert has(root / "A/Caso.txt", "caso") and has(root / "B/Caso.txt", "caso"), "se perdió al cambiar mayúsculas"
        if os.name == "nt":  # una unión no detiene la sincronización y se avisa
            sp.run(["cmd", "/c", "mklink", "/J", str(root / "A/enlace"), str(root / "B")], check=True, capture_output=True)
            (root / "A/sigue.txt").write_text("sigue")
            wait(lambda: has(root / "B/sigue.txt", "sigue"), 60, "con un enlace en la carpeta")
            wait(lambda: has(root / "perfil-A/status.json", "enlace"), 30, "no se avisó del enlace")
            assert not (root / "B/enlace").exists()
            os.rmdir(root / "A/enlace")
        assert a.poll() is None and b.poll() is None, "un cliente murió"
        print("OK  todo tipo de archivos y cambio de mayúsculas")

        # Exclusiones de B: no recibe ni envía, y al quitarlas no borra nada.
        def restart_b(rules):
            b.terminate(); b.wait()
            (root / "perfil-B/settings.json").write_text(json.dumps(
                {"maxFileMiB": 500, "checkSeconds": 3600, "exclude": rules}))
            return run("B")
        b = restart_b(["*.log", "privado/"])
        (root / "A/traza.log").write_text("de A")
        (root / "B/propio.log").write_text("de B")
        (root / "A/privado").mkdir()
        (root / "A/privado/s.txt").write_text("s")
        (root / "A/normal.txt").write_text("n")
        wait(lambda: has(root / "B/normal.txt", "n"), 60, "con exclusiones lo demás sigue")
        time.sleep(20)
        assert not (root / "B/traza.log").exists() and not (root / "B/privado").exists(), "llegó lo excluido"
        assert not (root / "A/propio.log").exists(), "se envió lo excluido"
        b = restart_b([])
        wait(lambda: has(root / "B/traza.log", "de A") and has(root / "B/privado/s.txt", "s")
             and has(root / "A/propio.log", "de B"), 90, "al quitar las exclusiones")
        print("OK  exclusiones sin borrar nada")
        assert a.poll() is None and b.poll() is None, "un cliente murió con las carpetas"
        print("OK  carpetas vacías: crear, borrar y cambiar entre archivo y carpeta")
        assert not (home / "registry.json").exists(), "el servidor guardó un registro"

        srv.terminate(); srv.wait(); time.sleep(2)
        start_server("h2")  # directorio vacío: solo existe el archivo de configuración
        (root / "A/tres.txt").write_text("tres")
        wait(lambda: has(root / "B/tres.txt", "tres"), 90, "sincronización tras reiniciar con disco vacío")
        assert a.poll() is None and b.poll() is None, "un cliente murió tras el reinicio"
        print("OK  reinicio con disco vacío sin repetir altas")

        assert control("sync") == 200, "sincronizar ahora falló"
        assert control("pause") == 200
        wait(lambda: panel_status().get("paused") and panel_status()["status"]["state"] == "Paused", 15, "no quedó en pausa")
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
