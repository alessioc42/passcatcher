#!/usr/bin/env python3
"""Builds the browser extension: unpacked directories and reproducible ZIPs. Standard library only."""

import argparse
import json
import re
import shutil
import sys
import time
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / "extension"
TARGETS = ("chromium", "firefox")
# The same fixed instant as SOURCE_DATE_EPOCH in build.sh.
ZIP_TIME = time.gmtime(1766400000)[:6]
MANIFEST_PARTS = {"manifest.base.json"} | {f"manifest.{target}.json" for target in TARGETS}
NAME_PATTERN = re.compile(r"\$([A-Za-z0-9_@]+)\$")


def fail(problems):
    for problem in problems:
        print(f"build_extension: {problem}", file=sys.stderr)
    sys.exit(1)


def read_json(path):
    def unique(pairs):
        result = dict(pairs)
        if len(result) != len(pairs):
            fail([f"duplicate key in {path.relative_to(ROOT)}"])
        return result

    return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique)


def app_version():
    manifest = (ROOT / "src/main/AndroidManifest.xml").read_text(encoding="utf-8")
    match = re.search(r'android:versionName="(\d+(?:\.\d+){0,3})"', manifest)
    if not match:
        fail(["no numeric android:versionName in src/main/AndroidManifest.xml"])
    return match.group(1)


def merge(base, extra):
    result = dict(base)
    for key, value in extra.items():
        if isinstance(value, dict) and isinstance(result.get(key), dict):
            result[key] = merge(result[key], value)
        else:
            result[key] = value
    return result


def source_files():
    files = []
    for path in SOURCE.rglob("*"):
        relative = path.relative_to(SOURCE)
        if relative.parts[0] == "tests" or relative.name in MANIFEST_PARTS:
            continue
        if any(part.startswith(".") or part.endswith("~") for part in relative.parts):
            continue
        if path.is_symlink():
            fail([f"symbolic link in the extension: {relative}"])
        if path.is_file():
            files.append(relative.as_posix())
    return sorted(files)


def check_locales(files, manifests):
    """Every locale has the same keys and placeholders, and the keys match what the code uses."""
    problems = []
    locales = {path.split("/")[1]: read_json(SOURCE / path)
               for path in files if re.fullmatch(r"_locales/[^/]+/messages\.json", path)}
    if "en" not in locales:
        fail(["_locales/en/messages.json is missing"])
    english = locales["en"]

    def shape(entry):
        placeholders = {name.lower(): value.get("content") for name, value in entry.get("placeholders", {}).items()}
        used = sorted({name.lower() for name in NAME_PATTERN.findall(entry.get("message", ""))})
        return placeholders, used

    for locale, messages in sorted(locales.items()):
        for key in sorted(set(english) ^ set(messages)):
            problems.append(f"locale {locale}: key '{key}' is not in both en and {locale}")
        for key, entry in sorted(messages.items()):
            placeholders, used = shape(entry)
            if not entry.get("message"):
                problems.append(f"locale {locale}: '{key}' is empty")
            if set(placeholders) != set(used):
                problems.append(f"locale {locale}: '{key}' declares and uses different placeholders")
            if key in english and (placeholders, used) != shape(english[key]):
                problems.append(f"locale {locale}: placeholders of '{key}' differ from en")

    used = {}
    for manifest in manifests:
        for key in re.findall(r"__MSG_([A-Za-z0-9_@]+)__", json.dumps(manifest)):
            used.setdefault(key, "manifest")
    for path in files:
        if path.endswith(".html"):
            text = (SOURCE / path).read_text(encoding="utf-8")
            for key in re.findall(r'\bdata-i18n(?:-label)?="([^"]*)"', text):
                used.setdefault(key, path)
        elif path.endswith(".js"):
            text = (SOURCE / path).read_text(encoding="utf-8")
            for key in re.findall(r"""\bt\(\s*['"]([^'"]*)['"]""", text):
                used.setdefault(key, path)
            # Keys must be literal, or unused and missing ones could not be found. i18n.js defines t().
            if path != "lib/i18n.js" and re.search(r"""\bt\(\s*[^\s'")]""", text):
                problems.append(f"{path}: t() needs a literal key")
    for key in sorted(set(used) - set(english)):
        problems.append(f"{used[key]}: message '{key}' is missing")
    for key in sorted(set(english) - set(used)):
        problems.append(f"message '{key}' is never used")
    if problems:
        fail(problems)


def write_unpacked(directory, files, manifest):
    if directory.exists():
        shutil.rmtree(directory)
    content = {name: (SOURCE / name).read_bytes() for name in files}
    content["LICENSE"] = (ROOT / "LICENSE").read_bytes()
    content["manifest.json"] = (json.dumps(manifest, indent=2, ensure_ascii=False) + "\n").encode("utf-8")
    for name, data in content.items():
        target = directory / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        target.chmod(0o644)
    for path in [directory, *directory.rglob("*")]:
        if path.is_dir():
            path.chmod(0o755)
    return content


def write_zip(path, content):
    path.parent.mkdir(parents=True, exist_ok=True)
    # Stored, not compressed: the bytes must not depend on the zlib version.
    with zipfile.ZipFile(path, "w", zipfile.ZIP_STORED) as archive:
        for name in sorted(content):
            info = zipfile.ZipInfo(name, ZIP_TIME)
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            archive.writestr(info, content[name], compress_type=zipfile.ZIP_STORED)
    path.chmod(0o644)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out-dir", type=Path, default=ROOT / "dist/extension", help="where the ZIPs go")
    parser.add_argument("--work-dir", type=Path, default=ROOT / "build/extension", help="where unpacked builds go")
    args = parser.parse_args()

    version = app_version()
    base = read_json(SOURCE / "manifest.base.json")
    manifests = {target: merge(merge(base, read_json(SOURCE / f"manifest.{target}.json")), {"version": version})
                 for target in TARGETS}
    files = source_files()
    check_locales(files, manifests.values())

    for target in TARGETS:
        unpacked = args.work_dir.resolve() / target
        if unpacked == SOURCE or SOURCE in unpacked.parents:
            fail(["--work-dir must not be inside extension/"])
        content = write_unpacked(unpacked, files, manifests[target])
        archive = args.out_dir.resolve() / f"PassCatcher-Companion-{version}-{target}-unsigned.zip"
        write_zip(archive, content)
        print(f"{target}: {unpacked} and {archive}")


if __name__ == "__main__":
    main()
