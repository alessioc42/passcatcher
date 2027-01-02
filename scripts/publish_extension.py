#!/usr/bin/env python3
"""Submits the browser extension to the Chrome Web Store and addons.mozilla.org. Needs openssl, otherwise standard library.

  check            tests the logins without changing anything
  status           shows what each store has and how its review stands
  submit X.Y.Z     uploads dist/extension/ and submits it for review. Running it again is safe.

The logins are in stores.json outside the repository, see store/README.md.
"""

import argparse
import base64
import hmac
import json
import os
import re
import secrets
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
STORE = ROOT / "store"
SIGNING = Path(os.environ.get("XDG_DATA_HOME") or Path.home() / ".local/share") / "passcatcher-signing"
CHROME = "https://chromewebstore.googleapis.com"
GOOGLE_TOKEN = "https://oauth2.googleapis.com/token"
MOZILLA = "https://addons.mozilla.org/api/v5/addons"
SITE = "https://passcatcher.alessioc42.dev"
# What ends up in the packages. Without a change here, a store already has the current extension.
SOURCES = ["extension", ":!extension/tests", "scripts/build_extension.py", "LICENSE"]
WAIT = 5
ATTEMPTS = 120


class StoreError(Exception):
    pass


def b64(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def jwt(algorithm, claims, sign):
    parts = [b64(json.dumps(part, separators=(",", ":")).encode()) for part in ({"alg": algorithm, "typ": "JWT"}, claims)]
    signed = ".".join(parts)
    return f"{signed}.{b64(sign(signed.encode()))}"


class NoRedirect(urllib.request.HTTPRedirectHandler):
    """A redirect would take the login along."""

    def redirect_request(self, *_):
        return None


OPENER = urllib.request.build_opener(NoRedirect)


def request(method, url, token=None, body=None, kind="application/json", missing_ok=False):
    data = json.dumps(body).encode() if isinstance(body, (dict, list)) else body
    headers = {"Accept": "application/json", "User-Agent": "extension-publisher"}
    if token:
        headers["Authorization"] = token
    if data is not None:
        headers["Content-Type"] = kind
    try:
        with OPENER.open(urllib.request.Request(url, data, headers, method=method), timeout=120) as response:
            return json.loads(response.read() or b"{}")
    except urllib.error.HTTPError as error:
        if missing_ok and error.code == 404:
            return None
        raise StoreError(f"{urllib.parse.urlsplit(url).netloc} answered {error.code}: "
                         f"{error.read(3000).decode(errors='replace')}") from None
    except (OSError, ValueError) as error:
        raise StoreError(f"{urllib.parse.urlsplit(url).netloc} did not answer properly: {error}") from None


def form(fields, name, file_name, content, content_type):
    boundary = secrets.token_hex(16)
    parts = [f'--{boundary}\r\nContent-Disposition: form-data; name="{key}"\r\n\r\n{value}\r\n'.encode()
             for key, value in fields.items()]
    parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"; filename="{file_name}"\r\n'
                 f"Content-Type: {content_type}\r\n\r\n".encode() + content + b"\r\n")
    return b"".join(parts) + f"--{boundary}--\r\n".encode(), f"multipart/form-data; boundary={boundary}"


def poll(ask, what):
    for _ in range(ATTEMPTS):
        result = ask()
        if result is not None:
            return result
        time.sleep(WAIT)
    raise StoreError(f"{what} takes too long. Look at the store and run this again.")


def released(version):
    tag = f"refs/tags/v{version}"
    return subprocess.run(["git", "rev-parse", "-q", "--verify", tag], cwd=ROOT, stdout=subprocess.DEVNULL).returncode == 0


def unchanged_since(known, version):
    """Whether the store's `known` version has the same extension as `version`, apart from the version number."""
    target = f"v{version}" if released(version) else "HEAD"  # Work may have gone on since the release.
    return released(known) and subprocess.run(
        ["git", "diff", "--quiet", f"v{known}", target, "--", *SOURCES], cwd=ROOT).returncode == 0


class Chrome:
    name = "Chrome Web Store"
    target = "chromium"

    def __init__(self, config):
        self.item = f"publishers/{config['publisherId']}/items/{config['itemId']}"
        self.account = json.loads(private(Path(config["serviceAccountFile"]).expanduser()).read_text())
        self.token = None

    def sign(self, data):
        # The key goes through a pipe, so it is never in the arguments or in a temporary file.
        read, write = os.pipe()
        os.write(write, self.account["private_key"].encode())
        os.close(write)
        try:
            result = subprocess.run(["openssl", "dgst", "-sha256", "-sign", f"/dev/fd/{read}"], input=data,
                                    pass_fds=[read], capture_output=True)
        finally:
            os.close(read)
        if result.returncode:
            raise StoreError("openssl could not use the key of the service account")
        return result.stdout

    def login(self):
        if not self.token:
            now = int(time.time())
            assertion = jwt("RS256", {"iss": self.account["client_email"], "aud": GOOGLE_TOKEN, "iat": now, "exp": now + 600,
                                      "scope": "https://www.googleapis.com/auth/chromewebstore"}, self.sign)
            answer = request("POST", GOOGLE_TOKEN, kind="application/x-www-form-urlencoded", body=urllib.parse.urlencode({
                "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer", "assertion": assertion}).encode())
            self.token = f"Bearer {answer['access_token']}"
        return self.token

    def fetch(self):
        return request("GET", f"{CHROME}/v2/{self.item}:fetchStatus", self.login())

    def versions(self):
        """Version and state of each revision, the submitted one first."""
        answer = self.fetch()
        if answer.get("takenDown") or answer.get("warned"):
            print(f"{self.name}: WARNING, there is a policy problem. Look at the developer dashboard.")
        found = []
        for key in ("submittedItemRevisionStatus", "publishedItemRevisionStatus"):
            revision = answer.get(key) or {}
            found += [(channel["crxVersion"], revision.get("state", "?"))
                      for channel in revision.get("distributionChannels", [])[:1] if channel.get("crxVersion")]
        return found

    def complete(self):
        pass  # The listing is filled in by hand.

    def submit(self, version, package, versions):
        waiting = [found for found, state in versions if state == "PENDING_REVIEW"]
        if waiting:
            raise StoreError(f"version {waiting[0]} is still being reviewed. Run this again afterwards, or cancel that "
                             "review in the developer dashboard.")
        answer = request("POST", f"{CHROME}/upload/v2/{self.item}:upload", self.login(), package.read_bytes(), "application/zip")
        state = answer.get("uploadState", "")
        if state.endswith("IN_PROGRESS"):
            def uploaded():
                now = self.fetch().get("lastAsyncUploadState", "")
                return None if now.endswith("IN_PROGRESS") else now
            state = poll(uploaded, "The upload")
        if state != "SUCCEEDED":
            raise StoreError(f"the upload ended with {state or 'no state'}")
        answer = request("POST", f"{CHROME}/v2/{self.item}:publish", self.login(), {})
        for warning in (answer.get("warningInfo") or {}).get("warnings", []):
            print(f"{self.name}: {warning.get('description') or warning.get('reason')}")


class Firefox:
    name = "Firefox Add-ons"
    target = "firefox"

    def __init__(self, config):
        self.issuer, self.secret = config["issuer"], config["secret"]
        self.id = json.loads((ROOT / "extension/manifest.firefox.json").read_text())["browser_specific_settings"]["gecko"]["id"]
        self.addon = f"{MOZILLA}/addon/{urllib.parse.quote(self.id, safe='@')}/"

    def login(self):
        now = int(time.time())
        claims = {"iss": self.issuer, "jti": secrets.token_hex(16), "iat": now, "exp": now + 240}
        return "JWT " + jwt("HS256", claims, lambda data: hmac.digest(self.secret.encode(), data, "sha256"))

    def versions(self):
        # An unknown add-on has no versions. The profile tells that from a wrong login.
        request("GET", f"{MOZILLA.removesuffix('/addons')}/accounts/profile/", self.login())
        answer = request("GET", f"{self.addon}versions/?filter=all_with_unlisted", self.login(), missing_ok=True)
        return [(entry["version"], (entry.get("file") or {}).get("status", "?")) for entry in (answer or {"results": []})["results"]
                if entry.get("channel") == "listed"]

    def submit(self, version, package, versions):
        body, kind = form({"channel": "listed"}, "upload", package.name, package.read_bytes(), "application/zip")
        upload = request("POST", f"{MOZILLA}/upload/", self.login(), body, kind)["uuid"]

        def validated():
            answer = request("GET", f"{MOZILLA}/upload/{upload}/", self.login())
            return answer if answer["processed"] else None
        answer = poll(validated, "The validation")
        if not answer["valid"]:
            messages = [f"{entry.get('type')}: {entry.get('message')} {entry.get('file') or ''}"
                        for entry in (answer.get("validation") or {}).get("messages", [])]
            raise StoreError("the validation failed:\n  " + "\n  ".join(messages))

        details = {"upload": upload, "license": "GPL-3.0-only", "compatibility": ["firefox"],
                   "approval_notes": (STORE / "reviewer-notes.txt").read_text(),
                   "release_notes": {"en-US": f"https://github.com/alessioc42/passcatcher/releases/tag/v{version}"}}
        if request("GET", self.addon, self.login(), missing_ok=True):
            request("POST", f"{self.addon}versions/", self.login(), details)
            return
        print(f"{self.name}: creating the listing")
        request("PUT", self.addon, self.login(), {**self.listing(), "version": details})

    def complete(self):
        """Adds what the first submission could not send along. The privacy policy comes last and marks the end."""
        policy = f"{self.addon}eula_policy/"
        if request("GET", policy, self.login()).get("privacy_policy"):
            return
        there = len(request("GET", self.addon, self.login()).get("previews") or [])
        for position, image in list(enumerate(sorted((STORE / "screenshots").glob("*.png"))))[there:]:
            body, kind = form({"position": position}, "image", image.name, image.read_bytes(), "image/png")
            request("POST", f"{self.addon}previews/", self.login(), body, kind)
        request("PATCH", policy, self.login(), {"privacy_policy": {"en-US": (STORE / "privacy.txt").read_text()}})
        print(f"{self.name}: the listing is complete")

    @staticmethod
    def listing():
        def summary(language):
            return json.loads((ROOT / f"extension/_locales/{language}/messages.json").read_text())["extDescription"]["message"]
        return {
            "name": {"en-US": "PassCatcher Companion"},
            "default_locale": "en-US",
            "categories": {"firefox": ["other"]},
            "summary": {"en-US": summary("en"), "de": summary("de")},
            "description": {"en-US": (STORE / "description.en.txt").read_text(), "de": (STORE / "description.de.txt").read_text()},
            "homepage": {"en-US": SITE},
        }


def private(path):
    if ROOT in path.resolve().parents:
        raise StoreError(f"{path} must be outside the repository")
    if path.stat().st_mode & 0o077:
        raise StoreError(f"others can read {path}. Run: chmod 600 '{path}'")
    return path


def stores():
    chosen = os.environ.get("PASSCATCHER_STORES")
    path = Path(chosen or SIGNING / "stores.json").expanduser()
    if not path.is_file():
        if chosen:
            raise StoreError(f"{path} from PASSCATCHER_STORES is missing")
        print(f"No store is set up, {path} is missing. See store/README.md.")
        return []
    config = json.loads(private(path).read_text())
    found = []
    for key, store in (("chrome", Chrome), ("firefox", Firefox)):
        if key in config:
            found.append(store(config[key]))
        else:
            print(f"{store.name}: not set up, skipped. See store/README.md.")
    return found


def package_of(store, version):
    path = ROOT / f"dist/extension/PassCatcher-Companion-{version}-{store.target}-unsigned.zip"
    if not path.is_file():
        raise StoreError(f"{path.relative_to(ROOT)} is missing. Run scripts/build_extension.py on the release commit.")
    with zipfile.ZipFile(path) as archive:
        built = json.loads(archive.read("manifest.json"))["version"]
    if built != version:
        raise StoreError(f"{path.name} contains version {built}")
    return path


def run(command, store, version):
    versions = store.versions()
    if command != "submit":
        print(f"{store.name}: " + (", ".join(f"{found} {state}" for found, state in versions[:3]) or "login works, no version yet"))
        return
    if version in dict(versions):
        print(f"{store.name}: already has {version} ({dict(versions)[version]})")
        store.complete()
        return
    # Rejected and cancelled versions don't count: there is something to submit again.
    good = [found for found, state in versions if state not in ("REJECTED", "CANCELLED", "disabled")]
    if good and unchanged_since(good[0], version):
        print(f"{store.name}: nothing changed since {good[0]}, nothing to submit")
        return
    store.submit(version, package_of(store, version), versions)
    print(f"{store.name}: submitted {version} for review")
    store.complete()


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=["check", "status", "submit"])
    parser.add_argument("version", nargs="?")
    args = parser.parse_args()
    if (args.command == "submit") != bool(args.version) or not re.fullmatch(r"\d+\.\d+\.\d+", args.version or "0.0.0"):
        parser.error("submit needs a version like 1.10.0, the others need none")
    failed = False
    try:
        available = stores()
    except (StoreError, KeyError, ValueError, OSError) as error:
        sys.exit(f"The setup of the stores is wrong: {type(error).__name__} {error}")
    for store in available:  # One store must not hold up the other.
        try:
            run(args.command, store, args.version)
        except (StoreError, LookupError, TypeError, ValueError, AttributeError, OSError) as error:
            failed = True
            print(f"{store.name}: FAILED, {error if isinstance(error, StoreError) else repr(error)}", file=sys.stderr)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
