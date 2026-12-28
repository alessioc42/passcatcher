#!/usr/bin/env python3
"""Generate byte-for-byte deterministic synthetic fixtures for every PassCatcher parser
and update SHA256SUMS. Real-world GitHub samples (generic_github.pkpass,
business_card_github.pkpass) live alongside these in src/test/resources/fixtures/.
"""
import argparse
import base64
import hashlib
import io
import json
import os
import zipfile

DEFAULT_OUT_DIR = os.path.join(
    os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
    "src", "test", "resources", "fixtures",
)
parser = argparse.ArgumentParser(description="Generate deterministic PassCatcher test fixtures.")
parser.add_argument("--out-dir", default=DEFAULT_OUT_DIR, help="Output directory for generated fixtures")
args = parser.parse_args()
OUT_DIR = os.path.abspath(args.out_dir)
os.makedirs(OUT_DIR, exist_ok=True)

FIXED_ZIP_TIME = (2026, 1, 1, 0, 0, 0)


def b64u(obj_or_bytes):
    raw = obj_or_bytes if isinstance(obj_or_bytes, bytes) else json.dumps(obj_or_bytes, separators=(",", ":")).encode("utf-8")
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii")


def write_text(name, content):
    path = os.path.join(OUT_DIR, name)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(content)


def build_zip_bytes(entries):
    # Store entries verbatim so zlib and zlib-ng produce identical fixture bytes.
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_STORED) as zf:
        for name, data in entries:
            zi = zipfile.ZipInfo(filename=name, date_time=FIXED_ZIP_TIME)
            zi.compress_type = zipfile.ZIP_STORED
            zi.create_system = 3  # Unix
            zi.external_attr = 0o644 << 16
            payload = data if isinstance(data, bytes) else data.encode("utf-8")
            zf.writestr(zi, payload)
    return buf.getvalue()


def write_zip(name, entries):
    with open(os.path.join(OUT_DIR, name), "wb") as f:
        f.write(build_zip_bytes(entries))


# 1. Apple Event Ticket .pkpass (modern barcodes[], semantics, nfc, webServiceURL, iso-8859-1, .lproj fallback)
event_pass = {
    "formatVersion": 1,
    "passTypeIdentifier": "pass.example.event",
    "serialNumber": "EVT-2026-001",
    "teamIdentifier": "TEAM123456",
    "organizationName": "Example Arena",
    "description": "Fixture Concert Ticket",
    "logoText": "Example Arena",
    "backgroundColor": "rgb(18, 24, 38)",
    "foregroundColor": "rgb(245, 247, 250)",
    "labelColor": "rgb(165, 180, 252)",
    "relevantDate": "2026-12-31T20:00:00+01:00",
    "webServiceURL": "https://passes.example.com/ws",
    "authenticationToken": "fixture-auth-token",
    "barcodes": [
        {"message": "1234567890", "format": "PKBarcodeFormatCode128", "altText": "1234567890"},
        {"message": "EVT-QR-2026", "format": "PKBarcodeFormatQR", "messageEncoding": "iso-8859-1", "altText": "EVT-QR-2026"},
    ],
    "semantics": {
        "eventName": "Winter Synth Live",
        "venueName": "Main Hall",
        "eventStartDate": "2026-12-31T20:00:00+01:00",
    },
    "nfc": {
        "message": "EVT-NFC-PAYLOAD",
        "encryptionPublicKey": "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE",
    },
    "eventTicket": {
        "primaryFields": [{"key": "event", "label": "EVENT", "value": "Winter Synth Live"}],
        "secondaryFields": [{"key": "seat", "label": "SEAT", "value": "A12"}],
        "auxiliaryFields": [{"key": "gate", "label": "GATE", "value": "North"}],
    },
}
write_zip("sample_event_ticket.pkpass", [
    ("pass.json", json.dumps(event_pass, indent=2)),
    ("de.lproj/logo.png", b"\x89PNG\r\n\x1a\nFAKE"),
    ("manifest.json", "{}"),
    ("signature", b"FAKE_PKCS7"),
])

# 2. Apple Multi-Pass Bundle .pkpasses
p1 = build_zip_bytes([("pass.json", json.dumps({"description": "Bundle Ticket 1", "barcode": {"format": "PKBarcodeFormatQR", "message": "BND-1"}}))])
p2 = build_zip_bytes([("pass.json", json.dumps({"description": "Bundle Ticket 2", "barcode": {"format": "PKBarcodeFormatCode128", "message": "BND-2"}}))])
write_zip("sample_bundle.pkpasses", [
    ("ticket1.pkpass", p1),
    ("ticket2.pkpass", p2),
])

# 3. PassAndroid .espass
espass_json = {
    "creator": "Example Rail",
    "description": "Berlin to Munich ICE",
    "accentColor": "#cc0000",
    "barCode": {"format": "AZTEC", "message": "UIC-918-DEMO-DATA", "alternativeText": "ICE 503"},
    "fields": [
        {"label": "Coach", "value": "24"},
        {"label": "Seat", "value": "61"},
    ],
}
write_zip("sample_train.espass", [("main.json", json.dumps(espass_json, indent=2))])

# 4. Apple Wallet Order Tracking .order
order_json = {
    "formatVersion": 1,
    "orderTypeIdentifier": "order.example.shop",
    "orderIdentifier": "ORD-FIXTURE-42",
    "orderNumber": "42001",
    "status": "open",
    "statusDescription": "In transit — arrives Friday",
    "createdAt": "2026-12-18T10:00:00Z",
    "updatedAt": "2026-12-19T12:00:00Z",
    "merchant": {"displayName": "Example Store"},
    "webServiceURL": "https://orders.example.com/ws",
    "authenticationToken": "order-fixture-token",
}
write_zip("sample_apple.order", [("order.json", json.dumps(order_json, indent=2))])

# 5. Google Wallet — Full Event Ticket JWT
gw_header = {"alg": "RS256"}
gw_event_payload = {
    "iss": "fixture-issuer@example.iam.gserviceaccount.com",
    "aud": "google",
    "typ": "savetowallet",
    "iat": 1700000000,
    "payload": {
        "eventTicketObjects": [{
            "id": "3388000000000000001.ticket_01",
            "classId": "3388000000000000001.class_01",
            "state": "active",
            "hexBackgroundColor": "#111827",
            "eventName": {"defaultValue": {"language": "en-US", "value": "Fixture Cinema Night"}},
            "barcode": {"type": "qrCode", "value": "GW-FIX-99", "alternateText": "GW-FIX-99", "renderEncoding": "UTF_8"},
            "seatInfo": {
                "section": {"defaultValue": {"value": "Hall 3"}},
                "seat": {"defaultValue": {"value": "K12,K13"}},
            },
            "reservationInfo": {"confirmationCode": "GW-FIX-99"},
            "validTimeInterval": {"end": {"date": "2026-12-31T22:00:00.000Z"}},
            "merchantLocations": [{"latitude": 50.1109, "longitude": 8.6821}],
            "heroImage": {"sourceUri": {"uri": "http://storage.googleapis.com/example/hero.png"}},
        }]
    },
}
write_text("google_wallet_event.url", f"https://pay.google.com/gp/v/save/{b64u(gw_header)}.{b64u(gw_event_payload)}.fixture_sig\n")

# 6. Google Wallet — Rotating TOTP Barcode JWT
gw_totp_payload = {
    "iss": "fixture-issuer@example.iam.gserviceaccount.com",
    "typ": "savetowallet",
    "payload": {
        "eventTicketObjects": [{
            "id": "demo.rotating.1",
            "hexBackgroundColor": "#1e293b",
            "eventName": {"defaultValue": {"value": "Live TOTP Test"}},
            "rotatingBarcode": {
                "type": "QR_CODE",
                "renderEncoding": "UTF_8",
                "valuePattern": "TKT-{totp_value_0}-{totp_timestamp_seconds}",
                "alternateText": "ROTATING DEMO",
                "totpDetails": {
                    "algorithm": "TOTP_SHA1",
                    "periodMillis": 30000,
                    "parameters": [{
                        "key": "3132333435363738393031323334353637383930",
                        "valueLength": 8,
                    }],
                },
            },
        }]
    },
}
write_text("google_wallet_rotating_totp.url", f"https://pay.google.com/gp/v/save/{b64u(gw_header)}.{b64u(gw_totp_payload)}.fixture_sig\n")

# 7. Google Wallet — Thin Object-ID-Only JWT
gw_thin_payload = {
    "iss": "fixture-issuer@example.iam.gserviceaccount.com",
    "typ": "savetowallet",
    "payload": {
        "eventTicketObjects": [{"id": "3388000000000000001.thin_obj"}]
    },
}
write_text("google_wallet_thin.url", f"https://pay.sandbox.google.com/gp/v/save/{b64u(gw_header)}.{b64u(gw_thin_payload)}.fixture_sig\n")

# 8. Samsung Wallet — Data Fetch (pdata), 3-part JWS-JWE, 5-part compact JWE
write_text("samsung_wallet_pdata.url", "https://a.swallet.link/atw/v3/DEMO_CERT/DEMO_CARD#Clip?pdata=TEST+REF%2F123\n")
sw_outer_hdr = b64u({"alg": "RS256", "kid": "partner-key-1"})
sw_outer_claims = b64u({"partnerId": "P-DEMO-1", "cdata": "encrypted-inner-jwe"})
write_text("samsung_wallet_jws_jwe.url", f"https://a.swallet.link/atw/v3/DEMO_CARD#Clip?cdata={sw_outer_hdr}.{sw_outer_claims}.sig\n")
sw_jwe_hdr = b64u({"alg": "RSA1_5", "enc": "A128GCM"})
write_text("samsung_wallet_compact_jwe.url", f"https://a.swallet.link/atw/v3/DEMO_CARD#Clip?cdata={sw_jwe_hdr}.cek.iv.ct.tag\n")

# 9. Huawei Wallet — JWE URL
hw_jwe_hdr = b64u({"alg": "RSA-OAEP-256", "enc": "A256GCM", "kid": "hw-demo-k1"})
write_text("huawei_wallet_jwe.url", f"wallet://com.huawei.wallet/walletkit/consumer/pass/save?content={hw_jwe_hdr}.cek.iv.ct.tag\n")

# 10. WaaS HTML landing page fixture
html = f"""<!doctype html>
<html>
<head><title>Your Pass</title></head>
<body>
  \u0130
  <!-- <a href="https://evil.example/comment.pkpass">comment</a> -->
  <script>var x = '<a href="https://evil.example/script.pkpass">script</a>';</script >
  <style>.a {{ content: '<a href="https://evil.example/style.pkpass">'; }}</style>
  <a data-href="https://evil.example/data.pkpass">data-href</a>
  <a href="https://walletpass.io?u=https%3A%2F%2Fevil.example%2Fbridge.pkpass">Bridge</a>
  <a href="https://passes.example.com/download/ticket.pkpass?v=1&amp;lang=en">Add to Apple Wallet</a>
  <a href="https://pay.google.com/gp/v/save/{b64u(gw_header)}.{b64u(gw_event_payload)}.fixture_sig">Add to Google Wallet</a>
</body>
</html>
"""
write_text("waas_landing.html", html)

# 11. Relative & protocol-relative HTML landing page fixture
rel_html = """<!doctype html>
<html><body>
  <a href="./dl/relative.pkpass?token=abc">Relative Apple</a>
  <a href="//cdn.example.com/passes/proto.pkpass">Protocol-relative</a>
</body></html>
"""
write_text("waas_relative_landing.html", rel_html)

# 12. Multi-object Google Wallet JWT fixture
gw_multi_payload = {
    "iss": "fixture-issuer@example.iam.gserviceaccount.com",
    "typ": "savetowallet",
    "payload": {
        "eventTicketObjects": [
            {
                "id": "3388000000000000001.multi_A",
                "eventName": {"defaultValue": {"value": "Group Concert — Seat 1"}},
                "barcode": {"type": "qrCode", "value": "MULTI-A"},
            },
            {
                "id": "3388000000000000001.multi_B",
                "eventName": {"defaultValue": {"value": "Group Concert — Seat 2"}},
                "barcode": {"type": "qrCode", "value": "MULTI-B"},
            },
        ]
    },
}
write_text("google_wallet_multi_object.url", f"https://pay.google.com/gp/v/save/{b64u(gw_header)}.{b64u(gw_multi_payload)}.sig\n")

# 13. Multi-parameter rotating TOTP Google Wallet JWT fixture
gw_multi_totp = {
    "iss": "fixture-issuer@example.iam.gserviceaccount.com",
    "typ": "savetowallet",
    "payload": {
        "eventTicketObjects": [{
            "id": "demo.multi.totp",
            "eventName": {"defaultValue": {"value": "Dual-Key Rotating Ticket"}},
            "rotatingBarcode": {
                "type": "QR_CODE",
                "valuePattern": "DUAL-{totp_value_0}-{totp_value_1}",
                "alternateText": "DUAL TOTP",
                "totpDetails": {
                    "algorithm": "TOTP_SHA1",
                    "periodMillis": 30000,
                    "parameters": [
                        {"key": "3132333435363738393031323334353637383930", "valueLength": 8},
                        {"key": "3132333435363738393031323334353637383930", "valueLength": 6},
                    ],
                },
            },
        }]
    },
}
write_text("google_wallet_multi_totp.url", f"https://pay.google.com/gp/v/save/{b64u(gw_header)}.{b64u(gw_multi_totp)}.sig\n")

# 14. .pkpass with [Aztec, Code128] barcode candidates
aztec_c128 = {
    "formatVersion": 1,
    "passTypeIdentifier": "pass.example.loyalty",
    "serialNumber": "LOY-99",
    "description": "Loyalty Card with Code 128 Fallback",
    "barcodes": [
        {"message": "AZTEC-RAW", "format": "PKBarcodeFormatAztec"},
        {"message": "LOY-128-99", "format": "PKBarcodeFormatCode128", "altText": "LOY-128-99"},
    ],
    "storeCard": {
        "primaryFields": [{"key": "member", "label": "MEMBER", "value": "Gold"}]
    },
}
write_zip("sample_aztec_code128.pkpass", [("pass.json", json.dumps(aztec_c128, indent=2))])

# Write deterministic SHA256SUMS manifest for all fixtures
sums_lines = []
for fn in sorted(os.listdir(OUT_DIR)):
    if fn == "SHA256SUMS":
        continue
    full = os.path.join(OUT_DIR, fn)
    if not os.path.isfile(full):
        continue
    with open(full, "rb") as f:
        digest = hashlib.sha256(f.read()).hexdigest()
    sums_lines.append(f"{digest}  {fn}")
write_text("SHA256SUMS", "\n".join(sums_lines) + "\n")

print("Generated deterministic fixtures & SHA256SUMS in", OUT_DIR)
for fn in sorted(os.listdir(OUT_DIR)):
    sz = os.path.getsize(os.path.join(OUT_DIR, fn))
    print(f"  {fn:<34} {sz:>9} B")
