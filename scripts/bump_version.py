"""Update the Android version and the current-version references together."""
import re
import sys
from pathlib import Path
from xml.etree import ElementTree

MANIFEST = Path("src/main/AndroidManifest.xml")
JAVA = Path("src/main/java/dev/alessioc42/passcatcher/AppVersion.java")
ANDROID = "{http://schemas.android.com/apk/res/android}"


def version(value):
    if not re.fullmatch(r"(?:0|[1-9]\d*)(?:\.(?:0|[1-9]\d*)){2}", value):
        sys.exit(f"Invalid version {value!r}. Expected X.Y.Z.")
    return tuple(map(int, value.split(".")))


def bump(target):
    root = ElementTree.parse(MANIFEST).getroot()
    current = root.attrib[ANDROID + "versionName"]
    code = int(root.attrib[ANDROID + "versionCode"])
    if version(target) < version(current):
        sys.exit("Refusing to decrease the app version.")
    if target == current:
        return  # Already prepared, including retries after a failed publish.

    edits = {
        MANIFEST: [(f'versionName="{current}"', f'versionName="{target}"'),
                   (f'versionCode="{code}"', f'versionCode="{code + 1}"')],
        JAVA: [(f'NAME = "{current}"', f'NAME = "{target}"'),
               (f'CODE = {code};', f'CODE = {code + 1};')],
        Path("README.md"): [(f"`v{current}` / code `{code}`", f"`v{target}` / code `{code + 1}`")],
        Path("CAPABILITIES.md"): [(f"Matrix (v{current})", f"Matrix (v{target})")],
        Path("AGENTS.md"): [(f'`{current}` (`versionCode="{code}"`)',
                            f'`{target}` (`versionCode="{code + 1}"`)')],
    }
    updated = {}
    for path, replacements in edits.items():
        text = path.read_text()
        for old, new in replacements:
            if text.count(old) != 1:
                sys.exit(f"Expected exactly one {old!r} in {path}")
            text = text.replace(old, new)
        updated[path] = text
    for path, text in updated.items():
        path.write_text(text)


if __name__ == "__main__":
    bump(sys.argv[1])
