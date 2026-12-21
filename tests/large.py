"""Two isolated clients, a loopback relay, random files and end-to-end SHA-256."""
import hashlib
import json
import os
import shutil
import sys
import time

import stress as lab


def status(i):
    f = lab.work / f"perfil-{i:02d}/status.json"
    return json.loads(f.read_text(encoding="utf-8")) if f.exists() else {}


def ready():
    return all(status(i).get("progress", {}).get("inSync") and status(i).get("onlinePeers") == 1
               for i in (1, 2))


def wait_for(condition, seconds):
    end = time.monotonic() + seconds
    while not condition():
        if time.monotonic() >= end or len(lab.alive()) < 2:
            raise RuntimeError(f"Timeout or client stopped: {[status(i).get('state') for i in (1, 2)]}")
        time.sleep(.1)


def transfer(i, size):
    other = 3 - i
    stage = lab.work / "source"
    digest = hashlib.sha256()
    with stage.open("wb") as out:
        for _ in range(size):
            data = os.urandom(1024 * 1024)
            out.write(data)
            digest.update(data)
    name = f"from-{i}.bin"
    source, dest = (lab.folder(j) / name for j in (i, other))
    start = time.monotonic()
    stage.rename(source)
    samples = set()

    def arrived():
        up = status(i).get("progress", {})
        down = status(other).get("progress", {})
        samples.add((round(up.get("upFraction", 0), 3), round(down.get("fraction", 0), 3)))
        return dest.exists()

    wait_for(arrived, 300)
    elapsed = time.monotonic() - start
    for path in (source, dest):
        with path.open("rb") as stream:
            check = hashlib.sha256()
            for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                check.update(chunk)
            if check.digest() != digest.digest():
                raise ValueError(f"SHA-256 mismatch: {path.name}")
    print(f"{i}->{other}: {size} MiB, {elapsed:.2f}s, {size / elapsed:.2f} MiB/s, "
          f"SHA-256 OK {digest.hexdigest()}, up/down samples {sorted(samples)[:15]}", flush=True)
    wait_for(ready, 90)
    return name, digest.digest()


def phase_large():
    size = int(sys.argv[1]) if len(sys.argv) > 1 else 128
    if not 1 <= size <= 500 or shutil.disk_usage(lab.work).free < (size * 9 + 384) * 1024**2:
        raise SystemExit("Use 1-500 MiB and ensure enough free space for two copies and caches")
    expected = dict(transfer(i, size) for i in (1, 2))
    expected["hola.txt"] = hashlib.sha256(b"hola").digest()
    for i in (1, 2):
        names = {f.name for f in lab.folder(i).iterdir()} - {".sync-root"}
        if names != set(expected):
            raise ValueError(f"Unexpected final inventory: {names ^ set(expected)}")
        for name, digest in expected.items():
            with (lab.folder(i) / name).open("rb") as stream:
                check = hashlib.sha256()
                for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                    check.update(chunk)
                if check.digest() != digest:
                    raise ValueError(f"Final hash mismatch: {name}")
    print("Both inventories confirmed", flush=True)


if __name__ == "__main__":
    lab.N = 2
    lab.ONLY = []
    lab.PHASES = [phase_large]
    try:
        lab.main()
    finally:
        for process in [*lab.clients.values(), lab.server]:
            if process is not None:
                process.wait(timeout=20)
        shutil.rmtree(lab.work)

