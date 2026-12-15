"""Restore the exact external inputs for one Rovegram client. Python >= 3.11."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile
from urllib.parse import urlsplit
from urllib.request import urlopen
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parent


def destination(name):
    path = ROOT / name
    if path.resolve() != path or not path.is_relative_to(ROOT) or path == ROOT:
        raise ValueError(f"Unsafe path: {name}")
    return path


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def restore_tree(name, spec, offline):
    target = destination(name)
    ref = spec["commit"]
    remote = spec["upstream"]
    if not re.fullmatch(r"[a-f0-9]{40}", ref) or remote not in {
        "https://github.com/dkaraush/tinylid.git",
        "https://github.com/TelegramMessenger/widget-sandbox.git",
    }:
        raise ValueError("Unsupported source origin or revision")

    def verify(directory):
        for relative, expected in spec["files"].items():
            file = directory / relative
            if (file.resolve() != file or not file.is_relative_to(directory)
                    or sha256(file.read_bytes()) != expected):
                raise ValueError(f"Source mismatch: {name}/{relative}")

    if target.exists():
        verify(target)
        return
    if offline:
        raise FileNotFoundError(name)
    target.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=target.parent) as folder:
        repo = Path(folder).resolve()
        subprocess.run(["git", "init", "--quiet", str(repo)], check=True)
        git = ["git", "-C", str(repo), "-c", "core.autocrlf=false", "-c", "core.longpaths=true"]
        subprocess.run(git + ["fetch", "--no-tags", "--depth=1", remote, ref], check=True)
        subprocess.run(git + ["checkout", "--quiet", "--detach", ref], check=True)
        verify(repo)
        for relative in spec["files"]:
            path = destination(name + "/" + relative)
            path.parent.mkdir(parents=True, exist_ok=True)
            with path.open("xb") as output:
                output.write((repo / relative).read_bytes())


def restore_file(name, spec, args):
    target = destination(name)
    if target.exists():
        data = target.read_bytes()
    elif args.mirror and (args.mirror / name).is_file():
        data = (args.mirror / name).read_bytes()
    elif spec.get("url") and not args.offline:
        url = spec["url"]
        if urlsplit(url).netloc != "raw.githubusercontent.com" or urlsplit(url).scheme != "https":
            raise ValueError("Unexpected download server")
        with urlopen(url, timeout=90) as response:
            data = response.read(64 * 1024 * 1024)
    elif name in {"runtime/translation/packaging/msvcp140.dll", "runtime/translation/packaging/runtime-files.json"} and args.portable_zip:
        with ZipFile(args.portable_zip) as archive:
            data = archive.read("Rovegram/modules/rovegram/translation/" + Path(name).name)
    else:
        raise FileNotFoundError(f"Supply {name} via --mirror or --portable-zip.")
    if sha256(data) != spec["sha256"]:
        raise ValueError(f"Digest mismatch: {name}")
    if not target.exists():
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open("xb") as output:
            output.write(data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true", help="Only verify local sources and inputs")
    parser.add_argument("--mirror", type=Path, help="Local directory with the same relative binary paths")
    parser.add_argument("--portable-zip", type=Path, help="Official Windows 1.1.0 ZIP containing the runtime DLL")
    args = parser.parse_args()
    for name, spec in json.loads((ROOT / "external-sources.json").read_bytes()).items():
        restore_tree(name, spec, args.offline)
        print("Verified", name)
    for name, spec in json.loads((ROOT / "external-inputs.json").read_bytes()).items():
        restore_file(name, spec, args)
        print("Verified", name)


if __name__ == "__main__":
    main()
