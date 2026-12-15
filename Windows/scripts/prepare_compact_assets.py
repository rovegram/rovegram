"""Prepare small, pinned translation assets without copying the Python runtime."""
from pathlib import Path
import hashlib
import json
import shutil
import argparse

ROOT = Path(__file__).resolve().parents[1]


def digest(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def prepare(destination):
    destination = Path(destination).resolve()
    if not destination.is_relative_to(ROOT) or destination.exists():
        raise ValueError('A new workspace destination is required')
    destination.mkdir(parents=True)
    source = ROOT / 'runtime/translation'
    for name in ['worker.py', 'rove_bpe.py', 'catalog.json']:
        shutil.copy2(source / name, destination / name)
    lock = json.loads((source / 'dependencies.lock.json').read_bytes())
    lock['python']['size'] = 12619664
    (destination / 'dependencies.lock.json').write_text(json.dumps(lock, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    archived = source / 'packaging'
    if archived.is_dir():
        for name in ['dependencies.lock.json', 'runtime-files.json', 'msvcp140.dll', 'python314._pth']:
            shutil.copy2(archived / name, destination / name)
        files = json.loads((destination / 'runtime-files.json').read_bytes())
        bpe = next(item for item in files if item['path'] == 'Lib/site-packages/rove_bpe.py')
        if bpe['sha256'] != digest(destination / 'rove_bpe.py'):
            raise ValueError('Archived runtime inventory does not match the BPE source')
        return {'files': len(files), 'runtimeBytes': sum(item['bytes'] for item in files),
                'assetsBytes': sum(item.stat().st_size for item in destination.iterdir())}
    raise FileNotFoundError("Missing translation packaging inputs")
