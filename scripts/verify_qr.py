#!/usr/bin/env python3
"""Render Java QrCodeEncoder bit matrices to PNG (at both constrained scale=2 and ideal scale=6)
and decode with OpenCV QRCodeDetector, plus independently decode ISO/IEC 15417 Code 128 Set B
patterns and mod-103 checksums. Uses explicit RuntimeErrors (survives python3 -O)."""
import base64
import sys
import numpy as np
import cv2

def check(cond, msg):
    if not cond:
        raise RuntimeError(msg)

# Independent ISO/IEC 15417 Code 128 bar/space width table (symbols 0..105)
C128_TABLE = [
    (2,1,2,2,2,2),(2,2,2,1,2,2),(2,2,2,2,2,1),(1,2,1,2,2,3),(1,2,1,3,2,2),(1,3,1,2,2,2),(1,2,2,2,1,3),(1,2,2,3,1,2),
    (1,3,2,2,1,2),(2,2,1,2,1,3),(2,2,1,3,1,2),(2,3,1,2,1,2),(1,1,2,2,3,2),(1,2,2,1,3,2),(1,2,2,2,3,1),(1,1,3,2,2,2),
    (1,2,3,1,2,2),(1,2,3,2,2,1),(2,2,3,2,1,1),(2,2,1,1,3,2),(2,2,1,2,3,1),(2,1,3,2,1,2),(2,2,3,1,1,2),(3,1,2,1,3,1),
    (3,1,1,2,2,2),(3,2,1,1,2,2),(3,2,1,2,2,1),(3,1,2,2,1,2),(3,2,2,1,1,2),(3,2,2,2,1,1),(2,1,2,1,2,3),(2,1,2,3,2,1),
    (2,3,2,1,2,1),(1,1,1,3,2,3),(1,3,1,1,2,3),(1,3,1,3,2,1),(1,1,2,3,1,3),(1,3,2,1,1,3),(1,3,2,3,1,1),(2,1,1,3,1,3),
    (2,3,1,1,1,3),(2,3,1,3,1,1),(1,1,2,1,3,3),(1,1,2,3,3,1),(1,3,2,1,3,1),(1,1,3,1,2,3),(1,1,3,3,2,1),(1,3,3,1,2,1),
    (3,1,3,1,2,1),(2,1,1,3,3,1),(2,3,1,1,3,1),(2,1,3,1,1,3),(2,1,3,3,1,1),(2,1,3,1,3,1),(3,1,1,1,2,3),(3,1,1,3,2,1),
    (3,3,1,1,2,1),(3,1,2,1,1,3),(3,1,2,3,1,1),(3,3,2,1,1,1),(3,1,4,1,1,1),(2,2,1,4,1,1),(4,3,1,1,1,1),(1,1,1,2,2,4),
    (1,1,1,4,2,2),(1,2,1,1,2,4),(1,2,1,4,2,1),(1,4,1,1,2,2),(1,4,1,2,2,1),(1,1,2,2,1,4),(1,1,2,4,1,2),(1,2,2,1,1,4),
    (1,2,2,4,1,1),(1,4,2,1,1,2),(1,4,2,2,1,1),(2,4,1,2,1,1),(2,2,1,1,1,4),(4,1,3,1,1,1),(2,4,1,1,1,2),(1,3,4,1,1,1),
    (1,1,1,2,4,2),(1,2,1,1,4,2),(1,2,1,2,4,1),(1,1,4,2,1,2),(1,2,4,1,1,2),(1,2,4,2,1,1),(4,1,1,2,1,2),(4,2,1,1,1,2),
    (4,2,1,2,1,1),(2,1,2,1,4,1),(2,1,4,1,2,1),(4,1,2,1,2,1),(1,1,1,1,4,3),(1,1,1,3,4,1),(1,3,1,1,4,1),(1,1,4,1,1,3),
    (1,1,4,3,1,1),(4,1,1,1,1,3),(4,1,1,3,1,1),(1,1,3,1,4,1),(1,1,4,1,3,1),(3,1,1,1,4,1),(4,1,1,1,3,1),(2,1,1,4,1,2),
    (2,1,1,2,1,4),(2,1,1,2,3,2)
]
check(len(C128_TABLE) == 106 and len(set(C128_TABLE)) == 106, "Invalid C128 reference table")
C128_MAP = {pat: idx for idx, pat in enumerate(C128_TABLE)}

lines = [line.rstrip("\n") for line in sys.stdin]
detector = cv2.QRCodeDetector()
device = sys.argv[1:] == ["--device"]
if device:
    def bitmap(name):
        prefix = "INSTRUMENTATION_RESULT: " + name + "="
        data = next(line[len(prefix):] for line in lines if line.startswith(prefix))
        image = cv2.imdecode(np.frombuffer(base64.b64decode(data), np.uint8), cv2.IMREAD_GRAYSCALE)
        check(image is not None, "Missing rendered bitmap")
        return image

    qr = bitmap("pcqr")
    check(detector.detectAndDecode(qr)[0] == "ART-TEST-2026", "Device QR decode failed")
    bars = bitmap("pc128")
    row = bars[bars.shape[0] // 2] < 128
    dark = np.flatnonzero(row)
    row = row[dark[0]:dark[-1] + 1]
    widths = np.diff(np.r_[0, np.flatnonzero(row[1:] != row[:-1]) + 1, row.size])
    scale = int(widths.min())
    check(np.all(widths % scale == 0), "Non-integral bar widths")
    bits = "".join("1" if bit else "0" for bit in row[::scale])
    lines = ["C128:" + base64.b64encode(b"ART-128").decode() + ":" + bits]

i = 0
count = 0
c128_count = 0
seen_versions_ecc = set()
expected_combos = {(v, e) for v in range(1, 21) for e in ("M", "L")}

while i < len(lines):
    if lines[i].startswith("C128:"):
        _, b64_payload, bits = lines[i].split(":", 2)
        expected = base64.b64decode(b64_payload).decode("utf-8")
        check(len(bits) > 0 and bits[0] == "1" and bits[-1] == "1", "Code128 must start and end with dark bar")
        runs = []
        cur, cnt = bits[0], 0
        for ch in bits:
            check(ch in ("0", "1"), f"Invalid C128 char {ch!r}")
            if ch == cur:
                cnt += 1
            else:
                runs.append(cnt)
                cur, cnt = ch, 1
        runs.append(cnt)
        check(runs[-7:] == [2, 3, 3, 1, 1, 1, 2], f"Invalid Stop pattern: {runs[-7:]}")
        body = runs[:-7]
        check(len(body) % 6 == 0, f"Invalid symbol run count: {len(body)}")

        codes = []
        for s in range(0, len(body), 6):
            chunk = tuple(body[s:s + 6])
            check(sum(chunk) == 11 and all(1 <= w <= 4 for w in chunk), f"Bad symbol: {chunk}")
            check((chunk[0] + chunk[2] + chunk[4]) % 2 == 0 and (chunk[1] + chunk[3] + chunk[5]) % 2 == 1,
                  f"ISO 15417 parity fail: {chunk}")
            check(chunk in C128_MAP, f"Unknown Code128 symbol: {chunk}")
            codes.append(C128_MAP[chunk])

        check(codes[0] in (104, 105), f"Expected Start B or C, got {codes[0]}")
        data_codes = codes[1:-1]
        check_code = codes[-1]
        expected_check = (codes[0] + sum(c * (idx + 1) for idx, c in enumerate(data_codes))) % 103
        check(check_code == expected_check, f"Checksum mismatch: {check_code} != {expected_check}")
        numeric = codes[0] == 105
        decoded = ""
        for c in data_codes:
            if numeric and c == 100:
                numeric = False
            elif not numeric and c == 99:
                numeric = True
            else:
                check(c <= (99 if numeric else 94), "Invalid symbol")
                decoded += f"{c:02d}" if numeric else chr(c + 0x20)
        check(decoded == expected, f"Code128 decode mismatch: {decoded!r} != {expected!r}")
        c128_count += 1
        print(f"  C128 OK (full decode + mod-103): len={len(expected)} ({len(bits)} modules)")
        i += 1
        continue

    if not lines[i].startswith("PAYLOAD:"):
        i += 1
        continue

    payload_rest = lines[i][len("PAYLOAD:"):]
    if ":" in payload_rest:
        charset_name, b64_expected = payload_rest.split(":", 1)
    else:
        charset_name, b64_expected = "UTF-8", payload_rest
    expected = base64.b64decode(b64_expected).decode("utf-8")
    i += 1
    check(i < len(lines) and lines[i].startswith("META:"), "Missing META line after PAYLOAD")
    meta_parts = lines[i][len("META:"):].split(",")
    ver = int(meta_parts[0])
    size = int(meta_parts[1])
    ecc = meta_parts[2]
    eci = int(meta_parts[3]) if len(meta_parts) >= 4 else -1
    check(size == 17 + 4 * ver, f"Invalid size {size} for version {ver}")
    i += 1

    rows = []
    found_end = False
    while i < len(lines):
        if lines[i] == "END":
            found_end = True
            i += 1
            break
        rows.append(lines[i])
        i += 1
    check(found_end, f"Missing END marker for V{ver} {ecc}")
    check(len(rows) == size, f"Row count mismatch: {len(rows)} != {size}")

    quiet = 4
    # Verify BOTH constrained mobile display scale (2 px/module) AND standard scale (6 px/module)
    for scale in (2, 6):
        dim = (size + quiet * 2) * scale
        img = np.full((dim, dim), 255, dtype=np.uint8)
        for y, row in enumerate(rows):
            check(len(row) == size, f"Col count mismatch: {len(row)} != {size}")
            for x, ch in enumerate(row):
                if ch == "1":
                    y0 = (y + quiet) * scale
                    x0 = (x + quiet) * scale
                    img[y0:y0 + scale, x0:x0 + scale] = 0
                elif ch != "0":
                    raise RuntimeError(f"Invalid matrix char {ch!r} at ({x}, {y})")

        expected_bytes = expected.encode(charset_name)
        if hasattr(detector, "detectAndDecodeBytes"):
            decoded_bytes, _, _ = detector.detectAndDecodeBytes(img)
            if not decoded_bytes and ver > 10:
                import zxingcpp
                result = zxingcpp.read_barcode(img, formats=zxingcpp.BarcodeFormat.QRCode)
                decoded_bytes = result.bytes if result else b""
                print(f"  Used ZXing-C++ for dense V{ver} {ecc} at scale {scale}")
            if decoded_bytes != expected_bytes:
                raise RuntimeError(
                    f"QR BYTE DECODE FAILED for V{ver} {ecc} ({charset_name}, ECI={eci}) at scale={scale}: "
                    f"expected={expected_bytes!r} decoded={decoded_bytes!r}"
                )
        else:
            decoded, _, _ = detector.detectAndDecode(img)
            if decoded.encode(charset_name) != expected_bytes:
                raise RuntimeError(
                    f"QR DECODE FAILED for V{ver} {ecc} ({charset_name}, ECI={eci}) at scale={scale}: expected={expected!r} decoded={decoded!r}"
                )
    count += 1
    seen_versions_ecc.add((ver, ecc))
    print(f"  QR OK (scale=2 & 6): V{ver:>2} ECC-{ecc} {charset_name:<10} ECI={eci:>2} ({len(expected.encode(charset_name)):>3} B)")

if device:
    check(c128_count == 1, "Missing device Code 128")
    print("Both Android view bitmaps independently decoded")
    sys.exit(0)

check(seen_versions_ecc == expected_combos,
      f"Missing QR version/ECC coverage: {sorted(expected_combos - seen_versions_ecc)}")
check(c128_count >= 4, f"Expected >= 4 Code128 samples, got {c128_count}")
print(f"ALL {count} QR MATRICES (scale 2 & 6, 40/40 V1-V20 M+L) + {c128_count} CODE128 BARCODES VERIFIED")
