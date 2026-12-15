"""Rebuild the app-local CPU runtime from locked official artifacts; no installer."""
from pathlib import Path, PurePosixPath
import argparse
import hashlib
import json
import shutil
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser()
parser.add_argument('--destination', type=Path, default=ROOT / 'runtime/translation/python')
args = parser.parse_args()
destination = args.destination.resolve()
if not destination.is_relative_to(ROOT) or destination == ROOT or destination.exists():
    raise RuntimeError('Choose a new directory inside the desktop workspace')
lock = json.loads((ROOT / 'runtime/translation/dependencies.lock.json').read_text('utf-8'))
cache = ROOT / 'cache/translation/locked'
cache.mkdir(parents=True, exist_ok=True)

def obtain(item):
    target = cache / item['filename']
    if not target.exists() or hashlib.sha256(target.read_bytes()).hexdigest() != item['sha256']:
        partial = target.with_suffix(target.suffix + '.partial')
        with urllib.request.urlopen(item['url'], timeout=60) as response, partial.open('wb') as output:
            shutil.copyfileobj(response, output)
        if hashlib.sha256(partial.read_bytes()).hexdigest() != item['sha256']:
            partial.unlink()
            raise RuntimeError('Downloaded artifact failed the locked SHA-256 check')
        partial.replace(target)
    return target

def extract(archive, directory):
    with zipfile.ZipFile(archive) as bundle:
        for name in bundle.namelist():
            member = PurePosixPath(name.replace('\\', '/'))
            if member.is_absolute() or '..' in member.parts or ':' in name:
                raise RuntimeError('Unsafe archive member')
        for entry in bundle.infolist():
            if entry.filename not in lock['excluded']:
                bundle.extract(entry, directory)

archives = [(item, obtain(item)) for item in [lock['python'], *lock['wheels']]]
sources = [(item, obtain(item)) for item in lock.get('sources', [])]
destination.mkdir()
extract(archives[0][1], destination)
site = destination / 'Lib/site-packages'
site.mkdir(parents=True)
for item, archive in archives[1:]:
    extract(archive, site)
(destination / 'python314._pth').write_text('python314.zip\n.\nLib/site-packages\n..\nimport site\n', encoding='utf-8')
msvcp = ROOT / 'tools/msvc/VC/Tools/MSVC/14.44.35207/bin/Hostx64/x64/msvcp140.dll'
shutil.copy2(msvcp, destination / 'msvcp140.dll')
for item, source in sources:
    # Source-only helper modules sit on the embedded interpreter's search path.
    shutil.copy2(source, site / item['filename'])
print(json.dumps({'runtime': str(destination), 'wheels': len(lock['wheels']), 'systemInstall': False}, ensure_ascii=True))
