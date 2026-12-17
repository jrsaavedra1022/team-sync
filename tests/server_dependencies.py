"""Check the libraries actually shipped in the server, including duplicate versions."""
import re
import sys
from pathlib import Path
from zipfile import ZipFile

# Tested baseline for the Spring Boot 4 migration, not a vulnerability database.
BASELINE = {
    "spring-boot": (4, 2, 1),
    "spring-core": (7, 1, 1),
    "spring-web": (7, 1, 1),
    "spring-webmvc": (7, 1, 1),
    "tomcat-embed-core": (11, 0, 30),
    "tomcat-embed-websocket": (11, 0, 30),
    "tomcat-embed-el": (11, 0, 30),
    "jackson-core": (3, 1, 9),
    "jackson-databind": (3, 1, 9),
    "log4j-api": (2, 26, 1),
}


def check(archive):
    errors = []
    with ZipFile(archive) as jar:
        names = jar.namelist()
    for artifact, minimum in BASELINE.items():
        pattern = re.compile(r"BOOT-INF/lib/" + re.escape(artifact) + r"-([0-9].*)\.jar")
        versions = [m[1] for path in names if (m := pattern.fullmatch(path))]
        if len(versions) != 1:
            errors.append(f"{artifact}: expected exactly one version, got {versions}")
        elif not re.fullmatch(r"\d+\.\d+\.\d+", versions[0]) or tuple(
            map(int, versions[0].split("."))
        ) < minimum:
            floor = ".".join(map(str, minimum))
            errors.append(f"{artifact}: expected stable >= {floor}, got {versions[0]}")
    if errors:
        raise SystemExit("\n".join(errors))
    print(f"OK: checked {len(BASELINE)} packaged server libraries")


if __name__ == "__main__":
    default = Path(__file__).resolve().parents[1] / "server/build/libs/sync-server.jar"
    check(Path(sys.argv[1]) if len(sys.argv) > 1 else default)
