"""Package a Windows client locally, without publishing or signing an update."""
from pathlib import Path
import hashlib
import json
import shutil
import subprocess
import zipfile
from prepare_compact_assets import prepare
from check_portable_layout import inspect_directory, inspect_zip

REPORT = 'modules/rovegram/rovegram-build.json'
VERSION_CODE = 20018
VERSION_NAME = '1.1.0'


ROOT = Path(__file__).resolve().parents[1]
OUTPUT_ROOT = ROOT / 'dist'


def ref(path, base):
    with path.open('rb') as stream:
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
    return {'path': path.relative_to(base).as_posix(), 'bytes': path.stat().st_size, 'sha256': digest}


def write_json(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def native_identity(executable, helper=False):
    result = subprocess.run([str(executable), '--identity' if helper else '--rovegram-build-info'],
                            capture_output=True, timeout=30, creationflags=subprocess.CREATE_NO_WINDOW)
    result.check_returncode()
    data = json.loads(result.stdout)
    if data['versionCode'] != VERSION_CODE or data['versionName'] != VERSION_NAME or data['clientChannel'] != 'local':
        raise ValueError('Unexpected compiled application identity')
    return data


def package(executable, delivery, *, upstream_version="7.5.3"):
    executable, delivery = Path(executable).resolve(), Path(delivery).resolve()
    if not executable.is_relative_to(ROOT) or not delivery.is_relative_to(ROOT):
        raise ValueError('Workspace paths required')
    identities = {'client': native_identity(executable), 'helper': native_identity(executable.with_name('RoveTranslation.exe'), True)}
    delivery.mkdir(parents=True, exist_ok=False)
    program = delivery / 'program'
    program.mkdir()
    shutil.copy2(executable, program / 'rovegram.exe')
    shutil.copy2(executable.with_name('RoveTranslation.exe'), program / 'rovetranslation.exe')
    if list(executable.parent.glob('*.dll')) or list(executable.parent.glob('*.rcc')):
        raise ValueError('Root DLL/RCC needs explicit loader-path handling; do not silently discard it')
    shutil.copytree(executable.parent / 'modules', program / 'modules', ignore=shutil.ignore_patterns('*.pdb', '*.ilk', '*.exp', '*.lib'))
    materials = program / 'modules/rovegram'
    prepare(materials / 'translation')
    # Public source/license delivery is separate from the user portable ZIP.
    legal = delivery / 'legal-materials'
    shutil.copytree(ROOT / 'notices', legal)
    for source, target in [('LICENSE', 'LICENSE.txt'), ('LEGAL', 'UPSTREAM-NOTICE.txt')]:
        shutil.copy2(ROOT / 'upstream' / f'tdesktop-{upstream_version}' / source, legal / target)
    if any('notices' in [part.casefold() for part in path.relative_to(program).parts]
           or path.name == '使用说明.txt' for path in program.rglob('*')):
        raise ValueError('Documentation must remain outside the user portable distribution')
    report = dict(schemaVersion=1, product='rovegram', platform='windows', arch='x64', package='portable',
                  channel='local', versionCode=VERSION_CODE, versionName=VERSION_NAME, upstreamVersion=upstream_version,
                  minOsBuild=19045,
                  files=[ref(p, program) for p in sorted(program.rglob('*')) if p.is_file()])
    write_json(program / REPORT, report)
    write_json(delivery / 'rovegram-build.json', report)
    failures = inspect_directory(program, package=True)
    if failures:
        raise ValueError(f'Unexpected package root: {failures}')
    zip_path = delivery / f'Rovegram-{VERSION_NAME}.zip'
    with zipfile.ZipFile(zip_path, 'x', zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
        for path in sorted(program.rglob('*')):
            if path.is_file():
                archive.write(path, 'Rovegram/' + path.relative_to(program).as_posix())
    if inspect_zip(zip_path):
        raise ValueError('ZIP root contract failed')
    print(zip_path)
