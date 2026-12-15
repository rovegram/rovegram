"""Read-only check of the portable root, including hidden entries and ZIP members."""
from pathlib import Path
import argparse
import json
import stat
import zipfile

ROOT = Path(__file__).resolve().parents[1]
POLICY = json.loads((ROOT / 'contracts/portable-layout-v2.json').read_text('utf-8'))


def check_entries(entries, package):
    directories = set(POLICY['rootDirectories'])
    files = set(POLICY['rootFiles'])
    errors = []
    present = set()
    for name, is_directory in entries:
        key = name.casefold()
        if key in present:
            errors.append(f'duplicate-root-entry:{name}')
        present.add(key)
        if key not in (directories if is_directory else files):
            errors.append(f'unexpected-root-entry:{name}')
        if package and key in set(POLICY['forbiddenPackageDirectories'] + POLICY['forbiddenPackageFiles']):
            errors.append(f'user-data-in-package:{name}')
    for name in POLICY['requiredPackageDirectories'] + POLICY['requiredPackageFiles']:
        if name not in present:
            errors.append(f'missing-root-entry:{name}')
    return errors


def inspect_directory(directory, package=False):
    directory = Path(directory)
    if not directory.is_dir():
        return ['not-a-directory']
    entries, errors = [], []
    for item in directory.iterdir():
        attrs = getattr(item.lstat(), 'st_file_attributes', 0)
        if item.is_symlink() or attrs & 0x400:
            errors.append(f'redirected-root-entry:{item.name}')
        entries.append((item.name, item.is_dir()))
    return errors + check_entries(entries, package)


def inspect_zip(path):
    errors, entries, seen = [], {}, set()
    wrapper = POLICY['zipRoot']
    with zipfile.ZipFile(path) as archive:
        for item in archive.infolist():
            name = item.filename
            parts = name.rstrip('/').split('/')
            key = name.rstrip('/').casefold()
            if (not parts or parts[0] != wrapper or '\\' in name
                    or any(p in ('', '.', '..') or ':' in p or p.endswith((' ', '.')) for p in parts)):
                errors.append('unsafe-or-unwrapped-zip-entry')
                continue
            if key in seen:
                errors.append('duplicate-zip-entry')
            seen.add(key)
            if stat.S_ISLNK(item.external_attr >> 16):
                errors.append('zip-symlink')
            if len(parts) == 1:
                if not item.is_dir():
                    errors.append('zip-wrapper-is-file')
                continue
            directory = len(parts) > 2 or item.is_dir()
            root_key = parts[1].casefold()
            previous = entries.get(root_key)
            if previous is not None and previous != directory:
                errors.append('zip-file-directory-collision')
            entries[root_key] = directory
    return sorted(set(errors + check_entries(entries.items(), True)))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('path', type=Path)
    parser.add_argument('--package', action='store_true', help='Reject user data in an extracted distribution')
    args = parser.parse_args()
    failures = inspect_zip(args.path) if args.path.suffix.casefold() == '.zip' else inspect_directory(args.path, args.package)
    print(json.dumps({'layoutVersion': 2, 'passed': not failures, 'errors': failures}, ensure_ascii=False))
    raise SystemExit(bool(failures))
