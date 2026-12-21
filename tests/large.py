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


def ready(count):
    for i in (1, 2):
        report = status(i)
        if report.get("files") != count or report.get("onlinePeers") != 1:
            return False
        if report.get("problems") or not report.get("progress", {}).get("inSync"):
            return False
    return True


def verify(path, expected):
    with path.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").digest() != expected:
            raise ValueError(f"SHA-256 mismatch: {path.name}")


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
    windows = set()

    def arrived():
        up = status(i).get("progress", {})
        receiver = status(other)
        down = receiver.get("progress", {})
        metrics = receiver["transferMetrics"]
        if not (0 <= metrics["windowBlocks"] <= 24 and 0 <= metrics["inFlightBlocks"] <= 32):
            raise ValueError(f"Invalid block budget: {metrics}")
        if metrics["windowBlocks"]:
            windows.add(metrics["windowBlocks"])
        samples.add((round(up.get("upFraction", 0), 3), round(down.get("fraction", 0), 3)))
        return dest.exists()

    wait_for(arrived, 300)
    elapsed = time.monotonic() - start
    for path in (source, dest):
        verify(path, digest.digest())
    print(f"{i}->{other}: {size} MiB, {elapsed:.2f}s, {size / elapsed:.2f} MiB/s, "
          f"SHA-256 OK {digest.hexdigest()}, windows {sorted(windows)}, up/down samples {sorted(samples)[:15]}", flush=True)
    wait_for(lambda: ready(i + 1), 90)
    return name, digest.digest()


def phase_large():
    size = int(sys.argv[1]) if len(sys.argv) > 1 else 128
    if not 1 <= size <= 500 or shutil.disk_usage(lab.work).free < (size * 9 + 384) * 1024**2:
        raise SystemExit("Use 1-500 MiB and ensure enough free space for two copies and caches")
    wait_for(lambda: ready(1), 90)
    expected = dict(transfer(i, size) for i in (1, 2))
    expected["hola.txt"] = hashlib.sha256(b"hola").digest()
    for i in (1, 2):
        names = {f.name for f in lab.folder(i).iterdir()} - {".sync-root"}
        if names != set(expected):
            raise ValueError(f"Unexpected final inventory: {names ^ set(expected)}")
        for name, digest in expected.items():
            verify(lab.folder(i) / name, digest)
    print("Both inventories confirmed", flush=True)


if __name__ == "__main__":
    # Stress tests trade throughput for fast startup. Measure sustained transfers
    # with the JVM's normal compiler unless reproducing the original baseline.
    if sys.argv[2:] not in ([], ["--tier1"]):
        raise SystemExit("Usage: python tests/large.py [MiB] [--tier1]")
    if "--tier1" not in sys.argv:
        lab.JAVA = [arg for arg in lab.JAVA if not arg.startswith("-XX:TieredStopAtLevel=")]
    print("JVM:", *lab.JAVA, flush=True)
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
