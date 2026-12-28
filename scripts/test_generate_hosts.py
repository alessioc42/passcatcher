"""Registry validation and manifest isolation checks."""
import json
import unittest
import xml.etree.ElementTree as ET

from generate_hosts import ROOT, render, unique_keys, validate


class RegistryTest(unittest.TestCase):
    def test_bad_routes(self):
        route = dict(host="tickets.example", pathSuffix=".pkpass", handler="direct")
        for change in (dict(host="*.example"), dict(host="a..example"), dict(host="127.0.0.1"),
                       dict(handler="unknown"), dict(pathSuffix=""), dict(pathSuffix=".*"),
                       dict(pathPrefix="/other/"), dict(pathSuffix=None)):
            with self.subTest(change=change), self.assertRaises(ValueError):
                validate([{**route, **change}])
        for rows in ([route, route], [dict(host="tickets.example", handler="direct", anyPath=True)],
                     [dict(host="tickets.example", handler="direct", pathPrefix="/")],
                     [dict(host="tickets.example", handler="direct")]):
            with self.assertRaises(ValueError):
                validate(rows)
        with self.assertRaises(ValueError):
            json.loads('{"host":"a.example","host":"b.example"}', object_pairs_hook=unique_keys)

    def test_manifest(self):
        rows = json.loads((ROOT / "hosts.json").read_text(encoding="utf-8"))
        template = (ROOT / "src/main/AndroidManifest.xml").read_text(encoding="utf-8")
        result = render(validate(rows), template)
        self.assertEqual(result, render(validate(list(reversed(rows))), template))
        android = "{http://schemas.android.com/apk/res/android}"
        actual = []
        for intent in ET.fromstring(result[0]).findall(".//intent-filter"):
            data = intent.findall("data")
            if any(d.get(android + "scheme") == "https" for d in data):
                self.assertEqual(len(data), 1)
                actual.append({k[len(android):]: v for k, v in data[0].attrib.items()})
        self.assertCountEqual(actual, [
            dict(scheme="https", **{k: v for k, v in row.items() if k not in ("handler", "anyPath")})
            for row in rows
        ])


if __name__ == "__main__":
    unittest.main()
