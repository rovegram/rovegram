"""Assemble a fresh, verified source tree. Requires Python 3.11+ and Git 2.45+."""
import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import subprocess
import tempfile
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parent
HOSTS = {"github.com", "gitlab.com", "chromium.googlesource.com"}


def location(base, name):
    key = PurePosixPath(name)
    if (not key.parts or str(key) != name or key.is_absolute() or "\\" in name or ":" in name
            or any(part.lower() in {"..", ".git"} for part in key.parts)):
        raise ValueError(f"Invalid source path {name!r}")
    file = base.joinpath(*key.parts)
    if file.resolve() != file or not file.is_relative_to(base):
        raise ValueError(f"Path outside source tree: {name}")
    return file


def write(base, name, data, executable=False):
    path = location(base, name)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("xb") as stream:
        stream.write(data)
    if executable:
        path.chmod(0o755)


def git(repo, *args):
    return ["git", "--no-lazy-fetch", "-C", str(repo), "-c", "core.longpaths=true", *args]


def tree(repo, ref):
    data = subprocess.check_output(git(repo, "ls-tree", "-rz", ref))
    result = {}
    for item in data.split(b"\0"):
        if not item:
            continue
        header, name = item.split(b"\t", 1)
        mode, kind, oid = header.split()
        if kind == b"blob" and mode in {b"100644", b"100755"}:
            result[name.decode("utf-8")] = (mode, oid)
    return result


def populate(repo, plan, target):
    items = tree(repo, plan["commit"])
    digest = hashlib.sha256()
    with tempfile.TemporaryFile() as requests:
        for name in plan["files"]:
            mode, oid = items[name]
            digest.update(mode + b" " + oid + b"\t" + name.encode("utf-8") + b"\0")
            requests.write(oid + b"\n")
        if digest.hexdigest() != plan["sha256"]:
            raise ValueError("Unexpected file set for " + plan["url"])
        requests.seek(0)
        with subprocess.Popen(git(repo, "cat-file", "--batch", "--buffer"),
                              stdin=requests, stdout=subprocess.PIPE) as proc:
            try:
                for name in plan["files"]:
                    mode, oid = items[name]
                    actual, kind, size = proc.stdout.readline().split()
                    data = proc.stdout.read(int(size))
                    if (kind != b"blob" or actual != oid or proc.stdout.read(1) != b"\n"
                            or hashlib.sha1(b"blob " + size + b"\0" + data).hexdigest().encode() != oid):
                        raise ValueError(f"Unexpected blob for {name}")
                    relative = plan["directory"] + name
                    if relative in plan.get("patches", {}):
                        data = data.replace(b"\r\n", b"\n")
                    write(target, relative, data, mode == b"100755")
            except BaseException:
                proc.kill()
                raise
            if proc.wait():
                raise RuntimeError("Failed to read " + plan["url"])


def restore(plan, target, local):
    url, ref = plan["url"], plan["commit"]
    if (not re.fullmatch(r"https://[a-z0-9.-]+/[A-Za-z0-9_./-]+", url)
            or urlsplit(url).hostname not in HOSTS or not re.fullmatch("[a-f0-9]{40}", ref)):
        raise ValueError(f"Invalid upstream {url}")
    if local is not None:
        repo = Path(local[plan["directory"]]).resolve(strict=True)
        populate(repo, plan, target)
        return
    with tempfile.TemporaryDirectory() as tmp:
        repo = Path(tmp)
        subprocess.run(["git", "init", "-q", str(repo)], check=True)
        subprocess.run(git(repo, "fetch", "--no-tags", "--depth=1", url, ref), check=True)
        populate(repo, plan, target)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("platform", choices=["Android", "Windows"])
    parser.add_argument("output", type=Path, help="A new directory outside this checkout")
    parser.add_argument("--local", type=Path, help="Offline JSON map from directory keys to Git repositories")
    args = parser.parse_args()
    target = args.output.resolve()
    if target.is_relative_to(ROOT) or target.exists():
        parser.error("Use a new output directory outside this checkout")
    source = ROOT / args.platform
    lock = json.loads((source / "sources.lock.json").read_bytes())
    local = json.loads(args.local.read_bytes()) if args.local else None
    target.mkdir(parents=True)
    for rel, entry in lock["project"].items():
        data = location(source, rel).read_bytes()
        if hashlib.sha256(data).hexdigest() != entry["sha256"]:
            raise ValueError(f"Changed project file: {rel}. Edit the assembled tree instead.")
        write(target, rel, data, entry.get("executable", False))
    for plan in lock["sources"]:
        print("Restoring", plan["directory"] or args.platform, flush=True)
        restore(plan, target, local)
    for plan in lock["sources"]:
        for rel, patch in plan.get("patches", {}).items():
            diff = location(source, patch["file"]).read_bytes()
            if hashlib.sha256(diff).hexdigest() != patch["sha256"]:
                raise ValueError("Patch integrity check failed: " + rel)
            subprocess.run(["git", "-c", "core.autocrlf=false", "-c", "core.longpaths=true", "apply", "--no-index", "--whitespace=nowarn",
                            "-"], input=diff, cwd=target, check=True)
            if hashlib.sha256(location(target, rel).read_bytes()).hexdigest() != patch["result"]:
                raise ValueError("Patched content mismatch: " + rel)
    print("Verified source tree:", target)
    print("Continue with restore_inputs.py and the platform README.")


if __name__ == "__main__":
    main()
