# PassCatcher Capability Matrix (v1.10.0)

PassCatcher is a zero-dependency, offline-first Android pass viewer designed for privacy-hardened devices (including GrapheneOS without Google Wallet or Apple Wallet).

## 1. Platform & Format Support

Requires Android 12 (API 31) or newer. [hosts.json](hosts.json) generates the
[HTTPS route list](docs/hosts.md), Android intent filters and runtime matcher.
Direct downloads such as `mobilepass.cineworld.co.uk/v1/Passes/pass.uk.co.cineworld.event.ticket` skip the initial prompt.
They do not follow HTML links. A redirect to a different origin or an unregistered
path on the same host needs approval.

| Format / Platform | Import | Offline Parsing | Metadata Inspection | Barcode Rendering | Updates / Polling | Notes & Boundaries |
|---|---|---|---|---|---|---|
| Apple Wallet `.pkpass` | Local file / Share / HTTPS | Yes | Selected fields (localized with text-format `pass.strings`, original `pass.json`, semantics, NFC metadata, lifecycle `voided`/`expirationDate`, images) | QR, Code 128 | Explicit Apple Web Service polling (`If-Modified-Since` resource-scoped) | PKCS#7 signatures are **not** cryptographically verified; disclosed via UI badge. Aggregate persisted fields capped at 1,024 (full original JSON preserved in `raw.json`). |
| Apple Multi-Pass `.pkpasses` | Local file / Share / HTTPS | Yes | Full (bundle Prev/Next navigation) | QR, Code 128 | Per-ticket identity-verified updates | Up to **50** nested passes per bundle within archive size limits. The batch saves atomically. |
| Apple Order `.order` | Local file / Share | Yes | Full (`order.json`, order `status`) | N/A (order metadata) | Explicit Apple Order Web Service polling (`AppleOrder` auth) | PKCS#7 signatures not verified. |
| PassAndroid `.espass` | Local file / Share | Yes | Full (`main.json`) | QR, Code 128 | No | Unsupported barcode formats display explicit notice + raw payload. |
| Google Wallet Save JWT (`pay.google.com`, `pay.sandbox.google.com`, raw JWT) | Intent / Share / Paste | Yes (100% offline) | Selected fields and matching class defaults for `eventTicketObjects`, `flightObjects`, `loyaltyObjects`, `offerObjects`, `transitObjects`, `giftCardObjects`, `genericObjects` (up to 50 objects) | Static QR/Code 128 + Live Rotating TOTP (`TOTP_SHA1` per Google contract; `TOTP_SHA256`/`TOTP_SHA512` as local RFC 6238 extensions; multi-key `parameters[0..7]`) | Re-import direct tokens. For provider links, re-fetch the original URL while available and match the ticket by ID. | Thin object-ID-only JWTs contain no inline barcode. Transit-specific `initialRotatingBarcodeValues` is explicitly detected and reported as unsupported. JWS signatures are not verified. Explicit `renderEncoding` is honored via ECI whitelist or rejected explicitly. |
| Airship Adaptive / Direct (`wallet-api.asnapieu.com`, `wallet-api.urbanairship.com`, `reach-api.urbanairship.com`) | Intent / Share / Paste | Fetch requires HTTPS | Full (via fetched `.pkpass` or redirected Google JWT) | QR, Code 128 | Explicit Re-fetch URL + Apple polling | Uses `User-Agent: iPhone` and `/ios` shortcut; pauses for user confirmation on cross-origin redirects; never contacts Google/Samsung/Huawei servers on redirect. |
| PassKit (`pub1.pskt.io`, `pub2.pskt.io`) | Intent / Share / Paste | Fetch requires HTTPS | Full | QR, Code 128 | Explicit Re-fetch URL | Cross-origin redirects always require user confirmation before network fetch. |
| Generic HTTPS Landing Pages | Share / Paste | Fetch requires HTTPS | Extracts `<a href>` `.pkpass` or wallet links | Via extracted pass | Via extracted pass | Always requires explicit user confirmation before fetching non-prelisted hosts or cross-origin redirects. |
| Samsung Wallet (`a.swallet.link/atw/...`) | Intent / Share / Paste | Yes | Read-only outer metadata (`cardId`, `certId`, `pdata`, unverified JWE/JWS header) | No (encrypted payload) | No | Payload is encrypted for Samsung Wallet's private key and cannot be decrypted locally. |
| Huawei Wallet (`wallet://com.huawei.wallet/...`, regional HTTPS) | Intent / Share / Paste | Yes | Read-only outer JWE protected header (`alg`, `enc`, `kid`) | No (encrypted payload) | No | Payload is encrypted for Huawei Wallet's private key and cannot be decrypted locally. |

## 2. Local File Discovery Note

Android file managers and email clients frequently provide opaque `content://` URIs without a visible `.pkpass`/`.espass`/`.order` file extension in the URI path, or use generic `application/octet-stream` / `application/zip` MIME types. When tapping a file directly does not offer PassCatcher in the Android resolver, use **Open file** (Android Storage Access Framework picker) or **Share → PassCatcher** (which inspects both `EXTRA_STREAM` and `ClipData` URIs directly).

## 3. Barcode Symbology Boundaries

| Symbology | Built-in Rendering | Specification Limits | Fallback Behavior |
|---|---|---|---|
| **QR Code** | **Yes** | ISO/IEC 18004 Byte mode, Versions 1–20 (up to 666 B at ECC M or 858 B at ECC L, reduced by ECI overhead), integer pixel scaling >= 1 px/module, 4-module quiet zone, whitelisted ECI charsets (`UTF-8` ECI 26, `ISO-8859-1` ECI 3, `ISO-8859-2` ECI 4, `ISO-8859-15` ECI 17, `Shift_JIS` ECI 20, `windows-1252` ECI 23, `US-ASCII` ECI 27). | Explicitly reports unsupported charset/length or wrapped narrow-screen warning; never silently corrupts bytes or draws sub-pixel bars. Expired rotating codes are immediately cleared at the period deadline. |
| **Code 128** | **Yes** | ISO/IEC 15417 Code Sets B and C (printable ASCII, up to 80 data and switch symbols or 160 decimal digits), mod-103 check digit, integer scaling >= 1 px/module, 10-module quiet zones. | Explicitly reports unsupported character/length or wrapped narrow-screen warning (with landscape guidance in fullscreen). |
| **Aztec, PDF417, Data Matrix, EAN-13, EAN-8, UPC-A** | No (pluggable via generic `MatrixData`/`LinearData` in `BarcodeSymbology`) | — | Selects a supported sibling candidate (QR / Code 128) if present in Apple `barcodes[]`; otherwise shows an unsupported-format notice. When an alternate label hides the static value, **Show barcode value** reveals it in either view. |

## 4. Security, Privacy & Fixture Provenance

- **Permissions:** Only `android.permission.INTERNET` (can be revoked on GrapheneOS; all local archives and Google Wallet JWTs work 100% offline).
- **At-rest encryption:** `meta.json`, `raw.json`, preserved original Apple `archive.pkpass` files, shared multi-object JWT sources, and persisted images are encrypted with AndroidKeyStore AES-256-GCM (`PCE1` envelope), with background migration and strict encrypted reads. Keystore security backing (StrongBox / TEE / Software) depends on device hardware.
- **Tutu Wallet companion handoff:** Supports direct zero-click auto-forward (and optional pass-through mode) into verified **Tutu** (`is.tutu.app`, pinned cert `fcfcb7b1…`) and legacy **Walt** (`is.walt.app`, pinned cert `6c8d5053…`). Individual Apple `.pkpass` archives up to 10 MiB retain their original bytes, including any signature. Bundles are rebuilt from complete, revision-checked members. Oversized originals and barcodes that cannot be represented losslessly stay local. Eligible static Google Wallet JWTs and `.espass` passes are synthesized into strictly validated unsigned `.pkpass`/`.pkpasses` archives (including QR, Aztec, PDF417, and Code 128) streamed from memory over a read-only `ContentProvider` (`PassExportProvider`, zero plaintext written to flash). Rotating TOTP tickets, thin ID-only Google JWTs, Samsung/Huawei encrypted links, and Apple `.order` files stay in PassCatcher.
- **Screen privacy & URL redaction:** `FLAG_SECURE` defaults to **ON** across all activities and dialogs; URL redaction displays only `scheme://host[:port]` (plus constant known protocol prefixes), never short token segments; all copied wallet URLs are marked sensitive in the clipboard, and clipboard writes are bounded below Android Binder IPC limits with SAF JSON export for larger payloads.
- **Signing isolation:** Development & instrumentation builds use `dev.alessioc42.passcatcher.dev` and an isolated dev-only keystore; release builds use `dev.alessioc42.passcatcher` and require an external keystore + exact 64-hex signer SHA-256 distinct from the dev key.
- **External test fixtures:** `generic_github.pkpass` (Passbook sample pass, MIT/public sample) and `business_card_github.pkpass` (Tim Oliver's public sample `.pkpass`) are pinned by SHA-256 in `src/test/resources/fixtures/SHA256SUMS`; all other fixtures are deterministically generated by `scripts/generate_fixtures.py`.

## 5. Network and export boundaries

PassCatcher keeps inactive Google tickets local. Expired and completed tickets require a valid end date in the past for conversion. Cancelled and revoked tickets retain a voided flag. If the issuer supplies no serial or object ID, automatic conversion and later exports of the same saved ticket use its local ID.

The app resolves each HTTPS destination, rejects private or reserved addresses, and connects to a validated numeric address. TLS and HTTP use the original issuer hostname. It refuses connections when Android selects an explicit proxy because the app cannot verify the proxy’s final destination. A confirmed redirect starts a fresh request without the original credentials or validators.

Apple JSON and single-object Google JWT payloads retain the source text. Multi-object tickets store a per-ticket JSON envelope and share one encrypted original source. Deleting one ticket removes the shared source before deleting its individual record. The remaining tickets retain their own payloads and lose access to the original link and provider refresh. PassCatcher also hides shared links for incomplete groups from older installations. Samsung and Huawei views export inspection summaries. Exports are plaintext and require confirmation. Rotating periods must be whole milliseconds from 1,000 through 86,400,000. The default for an omitted period is 30 seconds.

## 6. Browser companion

The optional receiver accepts passes from a paired browser extension on the same network. Everything it receives is encrypted and authenticated. It uses HTTP only as framing, because browsers cannot open an encrypted connection to a phone without a certificate. PassCatcher still never sends cleartext HTTP.

- **Pairing:** a random 80-bit code shown on the phone, valid once and for 5 minutes. It protects against anyone on the network, but not against someone who reads the code from the screen and is on the same network.
- **Transfer:** each pass uses new P-256 keys, combined with the paired secret, and AES-256-GCM. Recorded traffic cannot be decrypted later, even with the paired secret. This is not post-quantum secure.
- **Listening:** only while the receive screen is visible, on one private IPv4 address, for at most 5 minutes. With several networks, including a VPN such as Tailscale, NetBird or WireGuard, the screen lists all addresses and you choose. Wi-Fi goes first. It accepts only private addresses (`100.64.0.0/10` only on such a VPN address) and browser extension origins. Someone on the network can see that a phone is listening and can disturb a transfer, but cannot read or change it.
- **Confirmation:** the phone shows the sender, title, issuer and number of passes, never a barcode, number or seat. The issuer is what the pass states and is not verified.
- **Storage:** paired secrets are encrypted with a separate Android Keystore key. The browser stores its copy as a key that scripts cannot export. Malware with access to the browser profile can still use it.
- **Opening passes:** on websites that the user has allowed, Firefox opens a pass directly, also from links that work once and from forms. Chromium reads the finished download from disk if the user turns on **Allow access to file URLs** for the extension. Without that it downloads the pass a second time after asking for access to the site. If the site refuses that, the user picks the downloaded file. In Firefox this only remains for files that a page made itself and has already deleted.
- **Viewer:** the browser shows title, issuer, date, colour, logo and fields of one pass, and draws QR codes and Code 128. Until you click it, the code is covered by a made-up one. Aztec, PDF417 and other codes get a note instead. Links on a pass are shown as text. A file with several passes and wallet links show neither fields nor a code. Like in the app, nothing of this is verified.
- **Private windows:** if the user allows the extension there, Firefox keeps passes from private windows in them, and their downloads out of the normal list. The paired phones are the same everywhere. Chromium opens passes from incognito windows in a normal window.
- **Limits:** 16 MiB per file, 8 paired browsers, one waiting pass. IPv4 only. No support for proxies or for networks that isolate devices from each other.
- **Verified on:** an Android 16 emulator with a forwarded port, including the complete path from headless Chromium and Firefox. Choosing a VPN address was checked there with a simulated interface. Receiving was also tried by hand on a physical phone with GrapheneOS, over a NetBird VPN and over a hotspot.

## 7. Verification

The host suite uses Python with NumPy, OpenCV and ZXing-C++ for dense QR symbols. To install the additional test decoder locally, run `python3 -m pip install --target build/test-python zxing-cpp==3.2.2`. The APK contains no external decoder. Run `./test.sh` for host checks and `./test-android.sh --require-device` for Android checks. The release manifest distinguishes emulator runs from physical device runs. Before distributing to GrapheneOS users, repeat the device checks on the target hardware.
