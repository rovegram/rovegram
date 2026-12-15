"""Package the public Windows build as a local portable ZIP."""
from pathlib import Path
import re

import package_portable_layout as packaging
from package_portable_layout import ROOT, OUTPUT_ROOT


def read_version(source: Path) -> tuple[int, str, str]:
    core = source / "Telegram/SourceFiles/core"
    product = (core / "rovegram_version.h").read_text(encoding="utf-8")
    upstream = (core / "version.h").read_text(encoding="utf-8")
    number = re.search(r"#define ROVEGRAM_BUILD_NUMBER ([0-9]+)", product)
    version = re.search(r'#define ROVEGRAM_PRODUCT_VERSION "([0-9.]+)"', product)
    base = re.search(r'constexpr auto AppVersionStr = "([0-9.]+)"', upstream)
    if not (number and version and base) or source.name != f"tdesktop-{base[1]}":
        raise ValueError("Release headers and upstream directory must agree")
    return int(number[1]), version[1], base[1]


if __name__ == "__main__":
    source = ROOT / "upstream/tdesktop-7.5.3"
    code, version, base = read_version(source)
    packaging.VERSION_CODE = code
    packaging.VERSION_NAME = version
    packaging.package(
        ROOT / "build/release/Release/Rovegram.exe",
        OUTPUT_ROOT / f"portable-layout-{code}",
        upstream_version=base,
    )
