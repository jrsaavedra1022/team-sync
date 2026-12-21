"""Prepare a reproducible client archive, release checksums and the Pages directory."""
import hashlib
import re
import shutil
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

root = Path(__file__).resolve().parents[1]
release = root / 'build/release'
pages = root / 'build/pages'


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def package():
    version = re.search(r"version = '([0-9]+\.[0-9]+\.[0-9]+)'", (root / 'build.gradle').read_text())
    if not version:
        raise ValueError('Missing release version')
    for module, name in [('client', 'team-sync.jar'), ('server', 'sync-server.jar')]:
        with ZipFile(root / module / 'build/libs' / name) as jar:
            manifest = jar.read('META-INF/MANIFEST.MF').decode().splitlines()
            if f'Implementation-Version: {version[1]}' not in manifest:
                raise ValueError(f'{name} does not match {version[1]}. Rebuild before publishing.')
    for folder in (release, pages):
        if folder.exists():
            shutil.rmtree(folder)
        folder.mkdir(parents=True)
    client = release / 'team-sync.jar'
    server = release / 'sync-server.jar'
    archive = release / 'team-sync.zip'
    shutil.copyfile(root / 'client/build/libs/team-sync.jar', client)
    shutil.copyfile(root / 'server/build/libs/sync-server.jar', server)
    with ZipFile(archive, 'w') as bundle:
        bundle.writestr(ZipInfo(client.name), client.read_bytes(), compress_type=ZIP_DEFLATED)
    (release / 'SHA256SUMS').write_text(''.join(
        f'{digest(p)}  {p.name}\n' for p in (client, server, archive)
    ), encoding='ascii')
    for name in ('ventana.png', '.nojekyll'):
        shutil.copyfile(root / 'site' / name, pages / name)
    html = (root / 'site/index.html').read_text(encoding='utf-8')
    checksum = digest(archive)
    size = f'{archive.stat().st_size / 1024**2:.1f}'.replace('.', ',')
    for key, value in [
        ('@VERSION@', version[1]), ('@SHA256@', checksum),
        ('@ZIP_ID@', checksum[:16]), ('@SIZE@', size),
    ]:
        if html.count(key) != 1:
            raise ValueError(f'Invalid placeholder {key}')
        html = html.replace(key, value)
    (pages / 'index.html').write_text(html, encoding='utf-8')
    shutil.copyfile(archive, pages / archive.name)


if __name__ == '__main__':
    package()
