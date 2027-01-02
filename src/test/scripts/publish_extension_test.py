"""publish_extension.py against a fake of both stores. Run by test-companion.sh."""
import base64
import contextlib
import hashlib
import hmac
import io
import json
import os
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "scripts"))
import build_extension  # noqa: E402
import publish_extension as publisher  # noqa: E402

VERSION = build_extension.app_version()
UNCHANGED_SINCE = publisher.unchanged_since  # The other tests replace it.


def decode(part):
    return base64.urlsafe_b64decode(part + "=" * (-len(part) % 4))


class Stores(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def answer(self, code, body):
        data = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def handle_any(self):
        test = self.server.test
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        path = self.path.split("?")[0]
        test.calls.append((self.command, path, body))
        login = self.headers.get("Authorization", "")
        if path == "/token":
            return self.answer(200, {"access_token": "chrome-token"}) if test.google(body) else self.answer(401, {})
        if path.startswith("/amo"):
            if not test.mozilla(login):
                return self.answer(401, {"detail": "wrong login"})
        elif login != "Bearer chrome-token":
            return self.answer(401, {})
        self.answer(*test.replies.get((self.command, path), (404, {})))

    do_GET = do_POST = do_PUT = do_PATCH = handle_any


class PublishTest(unittest.TestCase):
    ADDON = "/amo/addons/addon/companion@passcatcher.alessioc42.dev/"
    ITEM = "publishers/pub/items/item"

    @classmethod
    def setUpClass(cls):
        cls.directory = tempfile.TemporaryDirectory()
        cls.base = Path(cls.directory.name)
        key = cls.base / "key.pem"
        subprocess.run(["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", key],
                       check=True, capture_output=True)
        cls.public = cls.base / "public.pem"
        subprocess.run(["openssl", "pkey", "-in", key, "-pubout", "-out", cls.public], check=True, capture_output=True)
        account = cls.base / "account.json"
        account.write_text(json.dumps({"client_email": "robot@example.com", "private_key": key.read_text()}))
        cls.config = cls.base / "stores.json"
        cls.config.write_text(json.dumps({
            "chrome": {"publisherId": "pub", "itemId": "item", "serviceAccountFile": str(account)},
            "firefox": {"issuer": "user:1", "secret": "s3cret"}}))
        account.chmod(0o600)
        cls.config.chmod(0o600)
        cls.packages = {}
        for target in ("chromium", "firefox"):
            cls.packages[target] = cls.base / f"{target}.zip"
            build_extension.write_zip(cls.packages[target], {"manifest.json": json.dumps({"version": VERSION}).encode()})

    @classmethod
    def tearDownClass(cls):
        cls.directory.cleanup()

    def setUp(self):
        self.calls = []
        self.server = HTTPServer(("127.0.0.1", 0), Stores)
        self.server.test = self
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        address = f"http://127.0.0.1:{self.server.server_port}"
        for name, value in {"CHROME": address, "GOOGLE_TOKEN": f"{address}/token", "MOZILLA": f"{address}/amo/addons", "WAIT": 0,
                            "ATTEMPTS": 3, "package_of": lambda store, _: self.packages[store.target]}.items():
            patch = mock.patch.object(publisher, name, value)
            patch.start()
            self.addCleanup(patch.stop)
        self.changed(True)
        self.replies = {
            ("GET", "/amo/accounts/profile/"): (200, {}),
            ("GET", self.ADDON): (200, {"id": 1}),
            ("GET", f"{self.ADDON}versions/"): (200, {"results": [self.firefox("1.0.0", "public")]}),
            ("GET", f"{self.ADDON}eula_policy/"): (200, {"privacy_policy": {"en-US": "x"}}),
            ("POST", "/amo/addons/upload/"): (201, {"uuid": "u1"}),
            ("GET", "/amo/addons/upload/u1/"): (200, {"processed": True, "valid": True}),
            ("POST", f"{self.ADDON}versions/"): (201, {}),
            ("GET", f"/v2/{self.ITEM}:fetchStatus"): (200, self.chrome("1.0.0")),
            ("POST", f"/upload/v2/{self.ITEM}:upload"): (200, {"uploadState": "SUCCEEDED"}),
            ("POST", f"/v2/{self.ITEM}:publish"): (200, {"state": "PENDING_REVIEW"}),
        }

    def changed(self, value):
        patch = mock.patch.object(publisher, "unchanged_since", lambda *_: not value)
        patch.start()
        self.addCleanup(patch.stop)

    @staticmethod
    def firefox(version, status):
        return {"version": version, "channel": "listed", "file": {"status": status}}

    @staticmethod
    def chrome(published=None, submitted=None, state="PENDING_REVIEW"):
        revision = lambda version, now: {"state": now, "distributionChannels": [{"crxVersion": version}]}
        return {**({"publishedItemRevisionStatus": revision(published, "PUBLISHED")} if published else {}),
                **({"submittedItemRevisionStatus": revision(submitted, state)} if submitted else {})}

    def google(self, body):
        from urllib.parse import parse_qs
        head, claims, signature = parse_qs(body.decode())["assertion"][0].split(".")
        file = self.base / "signature"
        file.write_bytes(decode(signature))
        good = subprocess.run(["openssl", "dgst", "-sha256", "-verify", self.public, "-signature", file],
                              input=f"{head}.{claims}".encode(), capture_output=True).returncode == 0
        return good and json.loads(decode(claims))["iss"] == "robot@example.com"

    def mozilla(self, login):
        head, claims, signature = login.removeprefix("JWT ").split(".")
        good = hmac.compare_digest(hmac.digest(b"s3cret", f"{head}.{claims}".encode(), hashlib.sha256), decode(signature))
        parsed = json.loads(decode(claims))
        return good and parsed["exp"] - parsed["iat"] <= 300

    def run_script(self, *args, config=None):
        output = io.StringIO()
        with mock.patch.object(sys, "argv", ["publish", *args]), \
                mock.patch.dict(os.environ, {"PASSCATCHER_STORES": str(self.config if config is None else config)}), \
                contextlib.redirect_stdout(output), contextlib.redirect_stderr(output):
            try:
                publisher.main()
            except SystemExit as end:
                code = end.code
        return code, output.getvalue()

    def sent(self):
        return [(method, path) for method, path, _ in self.calls if method != "GET" and path != "/token"]

    def body(self, method, path):
        return next(body for called, where, body in self.calls if (called, where) == (method, path))

    def test_submits_to_both(self):
        code, output = self.run_script("submit", VERSION)
        self.assertEqual(code, 0, output)
        self.assertEqual(self.sent(), [
            ("POST", f"/upload/v2/{self.ITEM}:upload"), ("POST", f"/v2/{self.ITEM}:publish"),
            ("POST", "/amo/addons/upload/"), ("POST", f"{self.ADDON}versions/")])
        self.assertEqual(self.body("POST", f"/upload/v2/{self.ITEM}:upload"), self.packages["chromium"].read_bytes())
        upload = self.body("POST", "/amo/addons/upload/")
        self.assertIn(self.packages["firefox"].read_bytes(), upload)
        self.assertIn(b'name="channel"\r\n\r\nlisted\r\n', upload)
        details = json.loads(self.body("POST", f"{self.ADDON}versions/"))
        self.assertEqual((details["upload"], details["license"], details["compatibility"]), ("u1", "GPL-3.0-only", ["firefox"]))

    def test_check_and_status_change_nothing(self):
        for command in ("check", "status"):
            code, output = self.run_script(command)
            self.assertEqual((code, self.sent()), (0, []), output)
            self.assertIn("1.0.0 PUBLISHED", output)
            self.assertIn("1.0.0 public", output)

    def test_running_again_submits_nothing(self):
        self.replies["GET", f"/v2/{self.ITEM}:fetchStatus"] = (200, self.chrome("1.0.0", VERSION))
        self.replies["GET", f"{self.ADDON}versions/"] = (200, {"results": [self.firefox(VERSION, "unreviewed")]})
        code, output = self.run_script("submit", VERSION)
        self.assertEqual((code, self.sent()), (0, []), output)

    def test_unchanged_extension_is_skipped_unless_it_was_rejected(self):
        self.changed(False)
        self.assertEqual((self.run_script("submit", VERSION)[0], self.sent()), (0, []))
        self.replies["GET", f"/v2/{self.ITEM}:fetchStatus"] = (200, self.chrome(None, "1.0.0", "REJECTED"))
        self.assertEqual(self.run_script("submit", VERSION)[0], 0)
        self.assertEqual(len(self.sent()), 2)

    def test_first_firefox_submission_creates_the_listing(self):
        self.replies["GET", self.ADDON] = self.replies["GET", f"{self.ADDON}versions/"] = (404, {})
        self.replies["GET", f"{self.ADDON}eula_policy/"] = (200, {"privacy_policy": None})
        self.replies["PUT", self.ADDON] = self.replies["PATCH", f"{self.ADDON}eula_policy/"] = (200, {})
        self.replies["POST", f"{self.ADDON}previews/"] = (201, {})
        only = self.base / "firefox.json"
        only.write_text(json.dumps({"firefox": {"issuer": "user:1", "secret": "s3cret"}}))
        only.chmod(0o600)
        # It breaks off after the first step. Mozilla then knows the version, and has one of the pictures.
        code, output = self.run_script("submit", VERSION, config=only)
        self.assertEqual(code, 1, output)
        listing = json.loads(self.body("PUT", self.ADDON))
        self.assertEqual(listing["version"]["upload"], "u1")
        self.assertLessEqual(max(map(len, listing["summary"].values())), 132)  # Chrome's limit, Mozilla allows 250.
        self.assertEqual(set(listing["description"]), {"en-US", "de"})
        self.assertEqual(self.sent()[-1], ("PUT", self.ADDON))
        self.calls.clear()
        self.replies["GET", self.ADDON] = (200, {"previews": [{"id": 1}]})
        self.replies["GET", f"{self.ADDON}versions/"] = (200, {"results": [self.firefox(VERSION, "unreviewed")]})
        code, output = self.run_script("submit", VERSION, config=only)
        self.assertEqual(code, 0, output)
        pictures = len(list((publisher.STORE / "screenshots").glob("*.png")))
        self.assertEqual(self.sent(), [("POST", f"{self.ADDON}previews/")] * (pictures - 1) + [("PATCH", f"{self.ADDON}eula_policy/")])

    def test_a_problem_in_one_store_does_not_stop_the_other(self):
        self.replies["GET", f"/v2/{self.ITEM}:fetchStatus"] = (200, self.chrome("1.0.0", "1.0.1"))
        code, output = self.run_script("submit", VERSION)
        self.assertEqual(code, 1)
        self.assertIn("1.0.1 is still being reviewed", output)
        self.assertEqual(self.sent(), [("POST", "/amo/addons/upload/"), ("POST", f"{self.ADDON}versions/")])

    def test_failures_are_reported(self):
        self.replies["GET", "/amo/addons/upload/u1/"] = (200, {
            "processed": True, "valid": False, "validation": {"messages": [{"type": "error", "message": "bad manifest"}]}})
        self.replies["POST", f"/upload/v2/{self.ITEM}:upload"] = (200, {"uploadState": "UPLOAD_IN_PROGRESS"})
        self.replies["GET", f"/v2/{self.ITEM}:fetchStatus"] = (200, {**self.chrome("1.0.0"), "lastAsyncUploadState": "FAILED"})
        code, output = self.run_script("submit", VERSION)
        self.assertEqual(code, 1)
        self.assertIn("bad manifest", output)
        self.assertIn("ended with FAILED", output)
        self.assertNotIn(("POST", f"/v2/{self.ITEM}:publish"), self.sent())

    def test_setup_problems(self):
        wrong = self.base / "wrong.json"
        wrong.write_text(json.dumps({"firefox": {"issuer": "user:1", "secret": "other"}}))
        wrong.chmod(0o600)
        code, output = self.run_script("check", config=wrong)
        self.assertEqual(code, 1)
        self.assertIn("answered 401", output)
        self.assertNotIn("other", output.replace("another", ""))
        wrong.chmod(0o644)
        self.assertIn("others can read", str(self.run_script("check", config=wrong)[0]))
        code, _ = self.run_script("check", config=self.base / "missing.json")
        self.assertIn("missing.json from PASSCATCHER_STORES is missing", str(code))
        with mock.patch.object(publisher, "SIGNING", self.base / "nothing"):
            code, output = self.run_script("check", config="")
        self.assertEqual(code, 0)
        self.assertIn("No store is set up", output)

    def test_compares_with_the_release_and_not_with_later_work(self):
        repository = self.base / "repository"
        file = repository / "extension/a.js"
        file.parent.mkdir(parents=True)

        def git(*args):
            subprocess.run(["git", "-c", "user.name=x", "-c", "user.email=x@example.com", "-c", "commit.gpgsign=false",
                            "-c", "tag.gpgsign=false", *args], cwd=repository, check=True, capture_output=True)

        def commit(content, tag=None, path=file):
            path.parent.mkdir(exist_ok=True)
            path.write_text(content)
            git("add", ".")
            git("commit", "-m", "x")
            if tag:
                git("tag", tag)
        git("init")
        commit("one", "v1.0.0")
        commit("test", "v1.0.1", repository / "extension/tests/a.js")
        commit("two")
        with mock.patch.object(publisher, "ROOT", repository):
            self.assertTrue(UNCHANGED_SINCE("1.0.0", "1.0.1"))
            self.assertFalse(UNCHANGED_SINCE("1.0.0", "1.0.2"))
            self.assertFalse(UNCHANGED_SINCE("0.9.0", "1.0.1"))


if __name__ == "__main__":
    unittest.main()
