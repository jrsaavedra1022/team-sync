"""Prueba de estrés con muchos clientes a la vez contra un servidor local.

    python tests/stress.py            # 20 clientes, todas las casuísticas
    python tests/stress.py 5          # 5 clientes

Cada fase hace cambios en las carpetas de distintos clientes y exige que todas acaben idénticas a lo
esperado. Un fallo se anota y la prueba sigue. Necesita los JAR compilados y Java 21 en el PATH.
"""

import hashlib
import json
import os
import random
import re
import shutil
import socket
import subprocess as sp
import sys
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from lab_env import lab_env

N = int(sys.argv[1]) if len(sys.argv) > 1 else 20
ONLY = sys.argv[2:]
base = Path(__file__).resolve().parents[1]
server_jar = base / "server/build/libs/sync-server.jar"
client_jar = base / "client/build/libs/team-sync.jar"
JAVA = ["java", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Xmx64m", "-Xss256k", "-jar"]
with socket.socket() as s:
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
url = f"http://127.0.0.1:{port}"

work = Path(tempfile.mkdtemp(prefix="stress-"))
rng = random.Random(7)
clients = {}
server = None
model = {}  # ruta -> bytes, o None si es carpeta
failures = []
locked = []  # operaciones que Windows rechazó al primer intento


def log(*a):
    print(f"[{time.strftime('%H:%M:%S')}]", *a, flush=True)


def folder(i):
    # En Windows, el prefijo permite rutas de más de 260 caracteres.
    plain = work / f"c{i:02d}"
    return Path("\\\\?\\" + str(plain)) if sys.platform == "win32" else plain


# --- Procesos ------------------------------------------------------------------------------------

def start_server():
    global server
    out = open(work / "server.log", "a")
    env = {**lab_env(), "SYNC_CONFIG": str(work / "config.json"), "SYNC_SERVER_HOME": str(work / "srv")}
    server = sp.Popen(JAVA + [str(server_jar), "--server.address=127.0.0.1", f"--server.port={port}"],
                      env=env, stdout=out, stderr=sp.STDOUT)
    for _ in range(100):
        try:
            socket.create_connection(("127.0.0.1", port), 1).close()
            return
        except OSError:
            time.sleep(0.5)
    raise SystemExit("el servidor no arrancó")


def env_of(i):
    return {**lab_env(), "SYNC_CLIENT_HOME": str(work / f"perfil-{i:02d}")}


def join(i):
    stdin = "\n".join([url, f"equipo{i:02d}", str(work / f"c{i:02d}"), "", f"u{i:02d}", "clave-de-prueba-123"]) + "\n"
    r = sp.run(JAVA + [str(client_jar), "join"], input=stdin, text=True, env=env_of(i),
               capture_output=True, timeout=120)
    if r.returncode:
        raise SystemExit(f"alta {i}: {r.stdout}{r.stderr}")


def start(i):
    out = open(work / f"c{i:02d}.log", "a")
    clients[i] = sp.Popen(JAVA + [str(client_jar), "run"], env=env_of(i), stdout=out, stderr=sp.STDOUT)


def stop(i):
    p = clients.pop(i)
    p.terminate()
    p.wait(20)


def alive():
    return [i for i, p in clients.items() if p.poll() is None]


# --- Operaciones (cambian el disco y lo esperado) ------------------------------------------------

def retry(action):
    for attempt in range(40):
        try:
            return action()
        except PermissionError as e:
            if attempt == 0:
                locked.append(str(e))
            time.sleep(0.25)
    return action()


def mkdir(i, path):
    retry(lambda: (folder(i) / path).mkdir(parents=True, exist_ok=True))
    parts = path.split("/")
    for n in range(1, len(parts) + 1):
        model["/".join(parts[:n])] = None


def put(i, path, data):
    if isinstance(data, str):
        data = data.encode()
    if "/" in path:
        mkdir(i, path.rsplit("/", 1)[0])
    retry(lambda: (folder(i) / path).write_bytes(data))
    model[path] = data


def under(path):
    return [k for k in list(model) if k == path or k.startswith(path + "/")]


def rm(i, path):
    target = folder(i) / path
    if target.is_dir():
        retry(lambda: shutil.rmtree(target))
    else:
        retry(target.unlink)
    for k in under(path):
        del model[k]


def mv(i, old, new):
    if "/" in new:
        mkdir(i, new.rsplit("/", 1)[0])
    retry(lambda: os.rename(folder(i) / old, folder(i) / new))
    moved = {new + k[len(old):]: model.pop(k) for k in under(old)}
    model.update(moved)


# --- Comprobación --------------------------------------------------------------------------------

seen = {}  # archivo -> (tamaño, fecha, contenido): no releer lo que no cambió
blobs = {}  # un solo ejemplar de cada contenido en memoria


def read(path):
    st = path.stat()
    known = seen.get(path)
    if not known or known[:2] != (st.st_size, st.st_mtime_ns):
        data = path.read_bytes()
        known = seen[path] = (st.st_size, st.st_mtime_ns, blobs.setdefault(data, data))
    return known[2]


def snapshot(i):
    root = folder(i)
    result = {}
    try:
        for dirpath, dirs, files in os.walk(root):
            rel = Path(dirpath).relative_to(root).as_posix()
            prefix = "" if rel == "." else rel + "/"
            for d in dirs:
                result[prefix + d] = None
            for f in files:
                if prefix == "" and f == ".sync-root" or f.startswith(".sync-tmp-"):
                    continue
                result[prefix + f] = read(Path(dirpath) / f)
    except OSError:
        return None
    return result


def describe(expected, got):
    if got is None:
        return "no se pudo leer"
    missing = sorted(set(expected) - set(got))
    extra = sorted(set(got) - set(expected))
    different = sorted(k for k in set(got) & set(expected) if got[k] != expected[k])
    return "  ".join(f"{name} {len(v)}: {v[:6]}" for name, v in
                     (("faltan", missing), ("sobran", extra), ("distintos", different)) if v)


def wait_until(expected_fn, seconds, stable):
    """Espera a que todos los clientes coincidan con lo esperado durante `stable` segundos."""
    end = time.time() + seconds
    since = None
    pending = {}
    while time.time() < end:
        expected = expected_fn()
        pending = {}
        for i in alive():
            got = snapshot(i)
            if got != expected:
                pending[i] = describe(expected, got)
                break  # basta uno para seguir esperando
        if not pending:
            since = since or time.time()
            if time.time() - since >= stable:
                return True, {}
        else:
            since = None
        time.sleep(1)
    expected = expected_fn()
    pending = {i: describe(expected, snapshot(i)) for i in alive() if snapshot(i) != expected}
    return not pending, pending


def fail(name, detail):
    failures.append(name)
    log("FALLO", name)
    for line in detail:
        log("     ", line)


def check(name, seconds=120, stable=3):
    """Todos deben quedar exactamente como el modelo."""
    start_time = time.time()
    ok, pending = wait_until(lambda: model, seconds, stable)
    dead = [i for i in clients if clients[i].poll() is not None]
    if dead:
        fail(name + " (clientes caídos)", [f"c{i:02d}" for i in dead])
    if ok:
        log(f"OK    {name}  ({time.time() - start_time:.0f}s)")
        return True
    fail(name, [f"c{i:02d}: {d}" for i, d in list(pending.items())[:4]] + [f"{len(pending)} clientes distintos"])
    realign()
    return False


def converge(name, seconds=180, stable=8):
    """Para choques sin resultado único: todos iguales entre sí. Devuelve lo que quedó."""
    start_time = time.time()
    ok, pending = wait_until(lambda: snapshot(alive()[0]), seconds, stable)
    if ok:
        log(f"OK    {name}  ({time.time() - start_time:.0f}s)")
    else:
        fail(name, [f"c{i:02d}: {d}" for i, d in list(pending.items())[:4]] + [f"{len(pending)} clientes distintos"])
    realign()
    return model


def realign():
    """Deja el modelo como está la mayoría, para que un fallo no arrastre a las fases siguientes."""
    views = {}
    for i in alive():
        got = snapshot(i)
        if got is not None:
            key = hashlib.sha1(repr(sorted((k, None if v is None else hashlib.sha1(v).hexdigest())
                                           for k, v in got.items())).encode()).hexdigest()
            views.setdefault(key, []).append(got)
    if views:
        model.clear()
        model.update(max(views.values(), key=len)[0])


def who(k):
    return 1 + k % N


def parallel(fn, items):
    with ThreadPoolExecutor(max_workers=16) as pool:
        list(pool.map(fn, items))


# --- Fases ---------------------------------------------------------------------------------------

NAMES = [
    "datos.json", "LEEME.md", ".env", ".env.local", "peticion.bru", "config.yml", "notas.txt",
    "feed.xml", "tabla.csv", "consulta.sql", "app.ts", "Main.java", ".gitignore", ".htaccess",
    "Makefile", "sin_extension", "con espacios y (paréntesis).txt", "año-ñandú-canción.md",
    "emoji-🚀.txt", "中文文件.txt", "doble.punto.tar.gz", "clave.pem", "temporal.tmp", "a.part",
    "~$informe.docx", "#almohadilla &y% [corchetes]{llaves}'.txt", "n" * 180 + ".txt", "MAYUS.TXT",
]


def phase_types():
    for n, name in enumerate(NAMES):
        put(who(n), "tipos/" + name, f"contenido de {name}")
    put(who(1), "tipos/vacio.txt", b"")
    put(who(2), "tipos/binario.bin", rng.randbytes(3 * 1024 * 1024))
    put(who(3), "tipos/grande.iso", rng.randbytes(20 * 1024 * 1024))
    put(who(4), "raiz.json", '{"raiz": true}')
    put(who(5), ".oculta/.dentro/.secreto", "s")
    put(who(6), "repo/.git/HEAD", "ref: refs/heads/main")
    put(who(7), "repo/node_modules/pkg/index.js", "module.exports = 1")
    check("crear todo tipo de archivos", 240)


def phase_updates():
    for n, name in enumerate(NAMES):
        put(who(n + 3), "tipos/" + name, f"actualizado {name} {n}")
    check("actualizar todos los tipos desde otro equipo", 180)
    put(who(1), "u/mismo-tamano.txt", "AAAA")
    check("crear para actualizar")
    put(who(2), "u/mismo-tamano.txt", "BBBB")
    check("mismo tamaño, otro contenido")
    for k in range(15):
        put(who(3), "u/rafaga.txt", f"version {k}")
        time.sleep(0.07)
    check("15 guardados seguidos")
    for k in range(5):
        with open(folder(who(4)) / "u/rafaga.txt", "ab") as f:
            f.write(b" +linea")
        model["u/rafaga.txt"] += b" +linea"
        time.sleep(0.4)
    check("añadir al final varias veces")
    put(who(5), "u/rafaga.txt", b"")
    check("vaciar un archivo")
    put(who(6), "u/atomico.json", "v1")
    check("guardado atómico: base")
    put(who(7), "u/atomico.json~nuevo", "v2")
    retry(lambda: os.replace(folder(who(7)) / "u/atomico.json~nuevo", folder(who(7)) / "u/atomico.json"))
    model["u/atomico.json"] = model.pop("u/atomico.json~nuevo")
    check("guardado atómico como el de los editores")
    put(who(8), "u/grande.bin", rng.randbytes(8 * 1024 * 1024))
    check("archivo grande: crear")
    put(who(9), "u/grande.bin", rng.randbytes(8 * 1024 * 1024))
    check("archivo grande: actualizar", 180)


def phase_deletes():
    for n, name in enumerate(NAMES[::2]):
        rm(who(n + 1), "tipos/" + name)
    check("borrar archivos de varios tipos", stable=20)
    put(who(2), "tipos/datos.json", "renace")
    check("volver a crear un archivo borrado")
    for k in range(3):
        rm(who(k), "tipos/datos.json")
        check(f"borrar y crear otra vez ({k + 1}/3): borrado")
        put(who(k + 1), "tipos/datos.json", "renace" if k % 2 else f"vuelta {k}")
        check(f"borrar y crear otra vez ({k + 1}/3): creado")
    rm(who(3), "tipos/datos.json")
    put(who(3), "tipos/datos.json", "inmediato")
    check("borrar y crear al instante", stable=20)


def phase_renames():
    put(who(1), "r/original.md", "uno")
    put(who(1), "r/otro.md", "dos")
    check("preparar renombrados")
    mv(who(2), "r/original.md", "r/nuevo.md")
    check("renombrar un archivo", stable=20)
    mv(who(3), "r/nuevo.md", "r/Nuevo.md")
    check("cambiar solo mayúsculas de un archivo", stable=20)
    mv(who(4), "r/Nuevo.md", "r/sub/a/Nuevo.md")
    check("mover un archivo a carpetas nuevas", stable=20)
    mv(who(5), "r/sub/a/Nuevo.md", "Nuevo.md")
    check("mover un archivo a la raíz", stable=20)
    mv(who(6), "Nuevo.md", "r/tmp-intercambio")
    mv(who(6), "r/otro.md", "Nuevo.md")
    mv(who(6), "r/tmp-intercambio", "r/otro.md")
    check("intercambiar el contenido de dos archivos", stable=20)


def phase_empty_folders():
    mkdir(who(1), "v/uno")
    mkdir(who(2), "v/dos")
    mkdir(who(3), "v/llena")
    put(who(3), "v/llena/algo.txt", "algo")
    check("crear carpetas vacías y una con contenido")
    mkdir(who(4), "v/p/a/b/c/d/e/f/g/h/i/j")
    check("10 niveles vacíos")
    mv(who(5), "v/uno", "v/dos/uno")
    check("meter una carpeta vacía en otra vacía", stable=20)
    mv(who(6), "v/dos", "v/llena/dos")
    check("meter carpetas vacías anidadas en una con contenido", stable=20)
    mv(who(7), "v/llena/dos/uno", "v/uno")
    check("sacar una carpeta vacía", stable=20)
    mv(who(8), "v/uno", "v/uno-renombrada")
    check("renombrar una carpeta vacía", stable=20)
    mv(who(9), "v/uno-renombrada", "v/UNO-renombrada")
    check("cambiar solo mayúsculas de una carpeta", stable=20)
    rm(who(10), "v/p")
    check("borrar 10 niveles de golpe", stable=20)
    mkdir(who(11), "v/p/a/b")
    check("volver a crear la carpeta borrada")
    rm(who(12), "v/p")
    check("borrarla otra vez", stable=20)


def phase_full_folders():
    for p in ("t/a/b/c/uno.json", "t/a/b/dos.md", "t/a/.env", "t/a/b/c/d/tres.bru"):
        put(who(1), p, p)
    mkdir(who(1), "t/a/b/hueca")
    mkdir(who(1), "t/destino")
    check("crear un árbol")
    mv(who(2), "t/a", "t/destino/a")
    check("meter un árbol dentro de otra carpeta", stable=20)
    mv(who(3), "t/destino/a", "t/a")
    check("devolverlo a su sitio", stable=20)
    for k in range(3):
        mv(who(4 + k), "t/a", "t/destino/a")
        check(f"ir y volver {k + 1}/3: ida", stable=5)
        mv(who(5 + k), "t/destino/a", "t/a")
        check(f"ir y volver {k + 1}/3: vuelta", stable=5)
    mv(who(7), "t/a", "t/renombrada")
    check("renombrar un árbol", stable=20)
    mv(who(8), "t/renombrada/b", "t/destino/b")
    check("separar una subcarpeta del árbol", stable=20)
    mv(who(9), "t/renombrada", "t/destino/b/c/renombrada")
    check("meter lo que queda dentro de la subcarpeta", stable=20)
    mv(who(10), "t/destino", "t/Destino")
    check("cambiar mayúsculas de un árbol", stable=20)
    rm(who(11), "t/Destino/b/c")
    check("borrar una subcarpeta con contenido", stable=20)
    rm(who(12), "t")
    check("borrar el árbol entero", stable=20)
    put(who(13), "x/cosa", "soy archivo")
    check("archivo que se volverá carpeta")
    rm(who(14), "x/cosa")
    mkdir(who(14), "x/cosa/dentro")
    check("archivo convertido en carpeta", stable=20)
    rm(who(15), "x/cosa")
    put(who(15), "x/cosa", "archivo otra vez")
    check("carpeta convertida en archivo", stable=20)


def phase_bulk():
    for k in range(300):
        put(who(1), f"muchos/g{k % 10}/f{k}.json", f'{{"n": {k}}}')
    for k in range(40):
        mkdir(who(1), f"muchos/vacias/v{k}")
    check("300 archivos y 40 carpetas vacías de una vez", 300)
    mv(who(2), "muchos", "muchisimos")
    check("renombrar esa carpeta", 300, stable=20)
    rm(who(3), "muchisimos")
    check("borrarla entera", 300, stable=20)


def phase_parallel_own():
    everyone = list(range(1, N + 1))
    for i in everyone:
        mkdir(i, "par")
    parallel(lambda i: [put(i, f"par/u{i:02d}/{n}", f"{i}-{n}") for n in
                        ("a.json", "b.md", ".env", "c.bru", "sub/d.txt")], everyone)
    check(f"{N} equipos creando a la vez", 300)
    parallel(lambda i: [put(i, f"par/u{i:02d}/{n}", f"nuevo {i}-{n}") for n in ("a.json", "b.md", "sub/d.txt")], everyone)
    check(f"{N} equipos actualizando a la vez", 300)
    parallel(lambda i: rm(i, f"par/u{i:02d}/c.bru"), everyone)
    check(f"{N} equipos borrando a la vez", 240, stable=20)
    parallel(lambda i: mv(i, f"par/u{i:02d}", f"par/final-{i:02d}"), everyone)
    check(f"{N} equipos renombrando su carpeta a la vez", 300, stable=20)
    parallel(lambda i: rm(i, f"par/final-{i:02d}") if i % 2 else put(i, f"par/final-{i:02d}/e.txt", "más"), everyone)
    check("la mitad borra su carpeta y la otra mitad crea", 300, stable=20)
    parallel(lambda i: put(i, f"par/todos/{i:02d}.txt", str(i)), everyone)
    check(f"{N} equipos creando en la misma carpeta nueva", 300, stable=20)
    rm(1, "par")
    check("borrar lo que todos habían creado", 240, stable=30)


def phase_conflicts():
    everyone = list(range(1, N + 1))
    put(1, "c/compartido.md", "base")
    check("archivo compartido")
    written = {f"edicion de {i}".encode() for i in everyone}
    parallel(lambda i: (folder(i) / "c/compartido.md").write_bytes(f"edicion de {i}".encode()), everyone)
    result = converge(f"{N} equipos editando el mismo archivo a la vez", 300, stable=25)
    kept = {v for k, v in result.items() if k.startswith("c/compartido") and v is not None}
    if result.get("c/compartido.md") not in written:
        fail("edición simultánea: el archivo principal no es de nadie", [str(result.get("c/compartido.md"))])
    log(f"      se conservaron {len(kept & written)} de {N} versiones (principal y copias)")

    put(1, "c/mismo.txt", "base")
    check("archivo para el mismo cambio")
    parallel(lambda i: (folder(i) / "c/mismo.txt").write_bytes(b"identico"), everyone)
    result = converge("todos escriben exactamente lo mismo", 180, stable=20)
    copies = [k for k in result if k.startswith("c/mismo.sync-conflict")]
    if copies or result.get("c/mismo.txt") != b"identico":
        fail("contenido idéntico no debería crear copias", copies[:5])

    put(1, "c/borrar-o-editar.txt", "base")
    check("borrar contra editar: base")
    parallel(lambda i: retry((folder(i) / "c/borrar-o-editar.txt").unlink) if i == 2
             else (folder(i) / "c/borrar-o-editar.txt").write_bytes(b"editado") if i == 3 else None, [2, 3])
    result = converge("uno borra mientras otro edita", 180, stable=25)
    if result.get("c/borrar-o-editar.txt") != b"editado":
        fail("borrar contra editar: debía ganar la edición", [str(result.get("c/borrar-o-editar.txt"))])

    mkdir(1, "c/carpeta")
    put(1, "c/carpeta/viejo.txt", "viejo")
    check("borrar carpeta contra añadir: base")
    parallel(lambda i: retry(lambda: shutil.rmtree(folder(2) / "c/carpeta")) if i == 2
             else (folder(3) / "c/carpeta/recien.txt").write_bytes(b"recien"), [2, 3])
    result = converge("uno borra la carpeta mientras otro añade dentro", 180, stable=25)
    log(f"      quedó: {sorted(k for k in result if k.startswith('c/carpeta'))}")
    if result.get("c/carpeta/recien.txt") != b"recien":
        fail("se perdió el archivo que se añadió mientras borraban la carpeta", [])

    mkdir(1, "c/disputa/dentro")
    check("dos renombran la misma carpeta: base")
    parallel(lambda i: retry(lambda: os.rename(folder(i) / "c/disputa", folder(i) / f"c/nombre-{i}")), [2, 3])
    result = converge("dos renombran la misma carpeta a la vez", 180, stable=25)
    log(f"      quedó: {sorted(k for k in result if k.startswith(('c/nombre', 'c/disputa')))}")


def random_ops(i, area, steps, seed):
    """Cambios al azar dentro de la zona propia de un equipo, así el resultado esperado es único."""
    r = random.Random(seed)
    for step in range(steps):
        files = [k for k in under(area) if model.get(k) is not None]
        dirs = [k for k in under(area) if k in model and model[k] is None]
        dirs = dirs or [area]
        op = r.choice(["crear", "crear", "actualizar", "borrar", "carpeta", "borrar-carpeta",
                       "renombrar", "mover-carpeta"])
        parent = r.choice(dirs)
        ext = r.choice([".json", ".md", ".env", ".bru", ".txt", ".yml"])
        if op == "crear" or not files and op in ("actualizar", "borrar", "renombrar"):
            put(i, f"{parent}/f{step}{ext}", f"{i}-{step}")
        elif op == "actualizar":
            put(i, r.choice(files), f"upd {i}-{step}")
        elif op == "borrar":
            rm(i, r.choice(files))
        elif op == "carpeta":
            if parent.count("/") < 6:
                mkdir(i, f"{parent}/d{step}")
        elif op == "borrar-carpeta" and parent != area:
            rm(i, parent)
        elif op == "renombrar":
            path = r.choice(files)
            mv(i, path, f"{path.rsplit('/', 1)[0]}/r{step}{ext}")
        elif op == "mover-carpeta" and parent != area:
            targets = [d for d in dirs + [area] if d != parent and not d.startswith(parent + "/")]
            target = f"{r.choice(targets)}/m{step}"
            if target.count("/") < 7:
                mv(i, parent, target)
        time.sleep(r.uniform(0.05, 0.6))


def phase_chaos():
    everyone = list(range(1, N + 1))
    for i in everyone:
        mkdir(i, f"caos/u{i:02d}")
    check("zonas para cambios al azar", 240)
    for turn in range(3):
        parallel(lambda i: random_ops(i, f"caos/u{i:02d}", 20, turn * 100 + i), everyone)
        check(f"caos {turn + 1}/3: {N} equipos, {20 * N} cambios al azar", 420, stable=25)
    rm(1, "caos")
    check("borrar toda la zona de caos", 300, stable=30)


def phase_offline():
    put(1, "off/queda.txt", "queda")
    put(1, "off/borrar.txt", "borrar")
    put(1, "off/editar.txt", "v1")
    put(1, "off/carpeta/sub/x.json", "x")
    put(1, "off/renombrar/y.md", "y")
    mkdir(1, "off/vacia")
    check("base antes de desconectar")
    away = list(range(max(2, N - 3), N + 1))
    for i in away:
        stop(i)
    rm(1, "off/borrar.txt")
    put(1, "off/editar.txt", "v2 mientras no estaban")
    rm(1, "off/carpeta")
    mv(1, "off/renombrar", "off/renombrada")
    rm(1, "off/vacia")
    put(1, "off/nuevo-conectados.txt", "n")
    check("cambios con varios equipos apagados", 180)
    # Los apagados cambian cosas propias antes de volver.
    for i in away:
        (folder(i) / f"off/desde-apagado-{i:02d}.bru").write_text(f"apagado {i}")
    for i in away:
        start(i)
    for i in away:
        model[f"off/desde-apagado-{i:02d}.bru"] = f"apagado {i}".encode()
    check("al volver se ponen al día sin resucitar lo borrado", 300, stable=40)

    stop(2)
    rm(2, "off/queda.txt")
    mkdir(2, "off/creada-apagado/dentro")
    put(2, "off/editar.txt", "editado apagado")
    start(2)
    check("lo que se borró y creó con la aplicación cerrada", 240, stable=30)


def phase_new_device():
    stop(N)
    shutil.rmtree(folder(N))
    shutil.rmtree(work / f"perfil-{N:02d}")
    join(N)
    start(N)
    check("un equipo nuevo recibe todo", 420, stable=20)


def phase_server_restart():
    server.terminate()
    server.wait(20)
    put(1, "srv/durante-caida.txt", "a")
    put(2, "srv/otro/b.txt", "b")
    mkdir(3, "srv/vacia")
    time.sleep(5)
    start_server()
    check("cambios hechos con el servidor caído", 300, stable=20)


def marker_back(i, seconds=60):
    mark = folder(i) / ".sync-root"
    end = time.time() + seconds
    while time.time() < end:
        if mark.is_file() and len(mark.read_text()) == 64:
            return
        time.sleep(1)
    fail("no volvió el marcador", [f"c{i:02d}"])


def wipe(i):
    retry(lambda: shutil.rmtree(folder(i)))


def phase_recovery():
    for n in range(30):
        put(1, f"rec/sub{n % 3}/f{n}.json", f"dato {n}")
    mkdir(1, "rec/vacia")
    check("base para recuperación")

    (folder(2) / ".sync-root").unlink()
    marker_back(2)
    check("borran el marcador con el cliente abierto")

    stop(2)
    (folder(2) / ".sync-root").unlink()
    start(2)
    marker_back(2)
    check("borran el marcador con el cliente cerrado")

    (folder(2) / ".sync-root").write_text("otra cosa")
    marker_back(2)
    check("marcador dañado")

    wipe(2)
    marker_back(2, 120)
    check("borran la carpeta con el cliente abierto", stable=25)

    stop(2)
    wipe(2)
    start(2)
    marker_back(2)
    check("borran la carpeta con el cliente cerrado", stable=25)

    stop(2)
    for item in folder(2).iterdir():
        retry(lambda: shutil.rmtree(item) if item.is_dir() else item.unlink())
    start(2)
    check("vacían la carpeta, marcador incluido", stable=25)

    retry(lambda: os.rename(folder(2), work / "c02-movida"))
    marker_back(2, 120)
    check("mueven la carpeta a otro sitio", stable=25)

    wipe(1)
    marker_back(1, 120)
    check("la borra quien había creado los archivos", stable=25)

    put(2, "rec/despues.txt", "sigue sincronizando")
    rm(2, "rec/sub1")
    check("después de todo, crear y borrar sigue funcionando")


def phase_long_names():
    longest = "n" * 250 + ".json"
    put(who(1), longest, "nombre de 255 caracteres")
    put(who(2), "largo/" + "á" * 200 + ".md", "acentos, 203 caracteres")
    deep = "/".join(f"{k}" + "d" * 118 for k in range(5))
    put(who(3), deep + "/" + "f" * 100 + ".txt", "ruta de unos 700 caracteres")
    mkdir(who(4), deep + "/vacia")
    check("nombres de 255 caracteres y rutas de 700", 240)
    mv(who(5), deep.split("/")[0], "movida-" + "m" * 100)
    check("mover una ruta muy larga", 240)
    rm(who(1), longest)
    rm(who(6), "largo")
    rm(who(2), "movida-" + "m" * 100)
    check("borrar nombres y rutas largas", 240)


def timed(name, seconds=300):
    start = time.time()
    ok, pending = wait_until(lambda: model, seconds, 0)
    took = time.time() - start
    if ok:
        log(f"OK    {name}  ({took:.1f}s)")
    else:
        fail(name, [f"c{i:02d}: {d}" for i, d in list(pending.items())[:2]])
        realign()
    return took


def phase_transfer():
    """Velocidad: tiempo real hasta que el otro equipo lo tiene, sin la espera de estabilidad."""
    r = random.Random(3)
    total = 0
    for n in range(400):
        data = r.randbytes(r.randint(2_000, 56_000))
        total += len(data)
        put(1, f"carpeta/d{n % 20:02d}/archivo{n:03d}.dat", data)
    took = timed(f"400 archivos pequeños ({total / 1e6:.1f} MB)")
    log(f"      {400 / took:.1f} archivos/s, {total / 1e6 / took:.2f} MB/s")
    big = 0
    for n in range(3):
        data = r.randbytes(3_700_000)
        big += len(data)
        put(1, f"grandes/g{n}.bin", data)
    took = timed(f"3 archivos grandes ({big / 1e6:.1f} MB)")
    log(f"      {big / 1e6 / took:.2f} MB/s")
    rm(1, "carpeta")
    rm(1, "grandes")
    timed("borrar todo")


PHASES = [phase_types, phase_updates, phase_deletes, phase_renames, phase_empty_folders,
          phase_full_folders, phase_bulk, phase_parallel_own, phase_conflicts, phase_chaos,
          phase_offline, phase_new_device, phase_server_restart, phase_recovery, phase_long_names, phase_transfer]


def main():
    global server_jar, client_jar
    # Keep running JVMs independent of subsequent Gradle builds.
    server_jar = Path(shutil.copy2(server_jar, work))
    client_jar = Path(shutil.copy2(client_jar, work))
    log(f"{N} clientes en {work}")
    users = []
    for i in range(1, N + 1):
        salt = bytes([i]) * 16
        digest = hashlib.pbkdf2_hmac("sha256", b"clave-de-prueba-123", salt, 600000)
        users.append({"user": f"u{i:02d}", "passwordHash": salt.hex() + ":" + digest.hex()})
    (work / "config.json").write_text(json.dumps(
        {"secret": "k" * 48, "maxDevicesPerUser": 2, "groups": [{"name": "Equipo", "users": users}]}))
    try:
        start_server()
        for i in range(1, N + 1):
            join(i)
        for i in range(1, N + 1):
            start(i)
        put(1, "hola.txt", "hola")
        if not check("arranque de todos", 300):
            raise SystemExit("no arrancaron")
        for phase in PHASES:
            if ONLY and phase.__name__[6:] not in ONLY:
                continue
            log("==", phase.__name__[6:])
            try:
                phase()
            except Exception as e:  # una operación imposible también es un hallazgo
                fail(phase.__name__ + " (la prueba no pudo operar)", [repr(e)])
                realign()
        report()
    finally:
        for p in list(clients.values()) + ([server] if server else []):
            if p.poll() is None:
                p.terminate()
    sys.exit(1 if failures else 0)


def report():
    log("== resumen")
    problems = {}
    for f in list(work.glob("c*.log")) + [work / "server.log"]:
        for line in f.read_text(errors="replace").splitlines():
            if re.search(r"Exception|Stopped|I/O error|Could not|Connection lost|Sync stopped", line):
                key = re.sub(r"[0-9a-f]{8,}|\d+", "#", line)[:150]
                problems[key] = problems.get(key, 0) + 1
    for line, count in sorted(problems.items(), key=lambda x: -x[1])[:12]:
        log(f"   aviso en registros x{count}: {line}")
    log(f"   operaciones rechazadas por Windows al primer intento: {len(locked)}")
    for line in locked[:3]:
        log("     ", line[:200])
    log(f"   fallos: {len(failures)}")
    for f in failures:
        log("     -", f)


if __name__ == "__main__":
    main()
