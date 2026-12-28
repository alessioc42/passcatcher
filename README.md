# PassCatcher

Offline-first Android wallet pass interceptor, viewer, and optional **[Tutu Wallet](https://tutu.is) companion** for GrapheneOS and Android—no Apple Wallet or Google Wallet required.

- **Minimal:** Pure Java + Android SDK, zero runtime dependencies, Android 12 or later (`minSdk 31`, `targetSdk 36`).
- **Private:** `INTERNET`-only permission (revocable for offline use), AES-256-GCM storage, `FLAG_SECURE` on by default, no backups, no cleartext HTTP, redacted URLs, EN/DE UI.
- **Tutu companion:** Forwards `.pkpass`, `.pkpasses`, `.espass`, and static Google Wallet JWTs directly into verified Tutu (`is.tutu.app`) with **zero clicks in PassCatcher**.

<table>
  <tr>
    <th width="25%" align="center">Browser → Tutu</th>
    <th width="25%" align="center">Ticket &amp; QR</th>
    <th width="25%" align="center">TOTP &amp; Code 128</th>
    <th width="25%" align="center">Tutu &amp; Inspector</th>
  </tr>
  <tr>
    <td width="25%" align="center"><img src="docs/screenshots/settings-browser-demo.gif" width="100%" alt="Browser intercept to Tutu"></td>
    <td width="25%" align="center"><img src="docs/screenshots/flow-ticket-qr.gif" width="100%" alt="Event ticket and fullscreen QR"></td>
    <td width="25%" align="center"><img src="docs/screenshots/flow-barcodes.gif" width="100%" alt="Rotating TOTP and Code 128 transit pass"></td>
    <td width="25%" align="center"><img src="docs/screenshots/flow-tutu-inspector.gif" width="100%" alt="Tutu companion and interception inspector"></td>
  </tr>
</table>

## Supported links

See the [generated domain and path table](docs/hosts.md). Android enables links per domain.
PassCatcher only requests matching paths. Sharing or pasting other HTTPS links still works
with confirmation before fetching.

To add a direct pass download, add a row to [hosts.json](hosts.json) like this one.

```json
{"host": "tickets.example.com", "pathSuffix": ".pkpass", "handler": "direct"}
```

Use a lowercase, exact DNS host and one case-sensitive rule (`path`, `pathPrefix` or
`pathSuffix`). A direct route allows a fetch without the initial prompt. Restrict it
to pass endpoints. It does not follow HTML links, and redirects outside the registered direct routes or to another origin need
confirmation. Only dedicated PassKit and WalletPasses bridge hosts may use `"anyPath": true`.
The other handlers implement provider-specific protocols.

Run `python3 scripts/generate_hosts.py --write-docs` and `./test.sh`. Commit the JSON
and updated table together. Builds generate the manifest filters and Java matcher in
the build directory. New domains require an app update and user selection in Android.

## Support Matrix

| Format / Platform | Support | Offline | Barcodes | Notes |
|---|---|---|---|---|
| **Apple `.pkpass` / `.pkpasses`** | Full | Local/Share | QR, Code 128 | Bundles up to 20; manual `webServiceURL` poll. Signatures not verified. |
| **Apple `.order`** | Metadata | Yes | — | Manual order polling; not forwarded to Tutu. |
| **PassAndroid `.espass`** | Full | Yes | QR, Code 128 | Unsupported barcode types show raw text. |
| **Google Wallet Save JWT** (inline) | Full | Yes | QR, Code 128, rotating TOTP | All 7 object types (max 50/JWT). Thin ID-only JWTs & `initialRotatingBarcodeValues` unsupported. |
| **Airship / PassKit links** | Full | Needs HTTPS | Via pass | Uses `User-Agent: iPhone` to fetch `.pkpass` directly. |
| **WalletPasses bridges / generic HTTPS** | Best-effort | Needs HTTPS | Via pass | Always confirms before fetching; cannot bypass logins or JS. |
| **Samsung / Huawei links** | Read-only | Yes | None | Vendor-encrypted payloads; outer metadata/JWE header only. |
| **In-app SDKs / NFC / payments / car keys** | None | — | — | No `PayClient`, Smart Tap, Apple VAS, EMV, or HCE. |

**Built-in barcodes:** QR Code (V1–20, ECC M/L, whitelisted ECI) and Code 128 (Sets B & C). Aztec, PDF417, Data Matrix, and EAN/UPC are not rendered locally—if a pass has a QR/Code 128 fallback it uses that, otherwise it shows raw text. *(Tutu renders Aztec & PDF417 natively when forwarded.)*

**Limits:** No issuer signature verification (PKCS#7/JWS), no explicit system HTTP proxy support, and JSON exports are unencrypted plaintext. See [CAPABILITIES.md](CAPABILITIES.md) for full technical bounds.

**Links (N/M)** shows how many supported web domains are enabled. Tap it to change your selection. Privacy, Tutu Wallet and Help are in the **⋮** menu.

## Tutu Companion Mode

Tutu accepts `.pkpass`/`.pkpasses` files but does not handle wallet URLs, Google JWTs, or `.espass`. Enable it via **⋮ → Tutu Wallet** on the home screen (optional **Pass-through mode** skips saving a copy in PassCatcher).

| Pass Type | Behavior | Clicks |
|---|---|---|
| Single `.pkpass` up to 10 MiB | Original archive preserved byte-for-byte | **0** (`Pass added` in Tutu) |
| Single static Google JWT / `.espass` | Converted to unsigned `.pkpass` (keeps QR, Aztec, PDF417, Code 128) | **0** (`Pass added` in Tutu) |
| Multi-pass `.pkpasses` / multi-object JWT | Packed as `.pkpasses` bundle | **1** (`Add passes` in Tutu) |
| Rotating TOTP / thin JWT / Samsung / Huawei / `.order` | Kept in PassCatcher | — |

PassCatcher keeps a local copy if a barcode cannot be converted losslessly or an original
archive exceeds the forwarding limit. You can save the original from the pass details.
Pending pass-through handoffs stay in memory across rotation and backgrounding. A failed
launch offers Retry or Discard. Android can reclaim that memory if it kills the process.
Opening Tutu does not confirm that Tutu finished importing the pass.

Auto-forward pins Tutu's official signing certificate (`is.tutu.app`, legacy `is.walt.app`) and streams staged bytes from memory over a non-exported `ContentProvider`.

## Android / GrapheneOS Setup

Google Play Services holds verified ownership of `pay.google.com` / `pay.sandbox.google.com`, and Android only lets you toggle **Open supported links** all-or-nothing per app.

- **Option A — One-tap `pay.google.com` interception (recommended):** Turn **Open supported links** **OFF** for **Google Play services** (and Google Wallet if installed), then add `pay.google.com` / `pay.sandbox.google.com` under PassCatcher → **Links → Add link**.
- **Option B — Disable nothing:** Keep Play Services' toggle **ON**. Enable PassCatcher's non-Google domains under **Links** (*Open by default*), and use **Share → PassCatcher** for `pay.google.com` links.

### What Option A Loses (29 Play Services Verified Links)

Play Services, FCM, Play Store, and in-app flows keep working; only **tapped HTTPS links** below open in your browser instead of Play Services:

| Feature | Domains | Impact |
|---|---|---|
| **Wallet / Pay & Apple wallet-share** (9) | `pay.google.com`, `pay.sandbox.google.com`, `wallet.google.com`, `walletshare.googleapis.com`, `staging-walletshare.sandbox.googleapis.com`, `wallet.apple.com{,.cn}`, `cert-wallet.apple.com{,.cn}` | Intended for `pay.*`; open Wallet app directly for cards. |
| **Digital Car Keys** (5) | `digitalkeypairing.org`, `dk-fleet-{us,emea}-e2e.bmw.com`, `relay.thinkey-server.com`, `pkl-rls-e.westeurope.cloudapp.azure.com` | Re-enable temporarily to pair/accept shared keys. |
| **Quick Share / Nearby** (4) | `quickshare.google`, `near.by`, `qr.quickshare.samsungcloud.com`, `qr.google` | QR/link opens break; Share sheet & tile still work. |
| **eSIM, Find My & Device Setup** (4) | `esimsetup.android.com`, `find-my.googleapis.com`, `www.android.com`, `gds.google.com` | Add eSIMs in *Settings → SIMs*; use Find My app/web. |
| **Account, Family, Enterprise & Short Links** (7) | `account.google.com`, `families.google.com`, `one.google.com`, `enterprise.google.com`, `recaptcha.{google.com,net}`, `g.co` | Mostly work in browser; reCAPTCHA widgets unaffected. |

## Build & Verify

Requires JDK 11+, Android SDK (`android-36`, build-tools `36.1.0`), and Python 3 with `numpy`, `opencv-python`, and `zxing-cpp==3.2.2` (host tests only: `python3 -m pip install --target build/test-python zxing-cpp==3.2.2`).

```bash
./test.sh                        # Registry and host tests + QR/Code 128 verification
./build.sh                       # Dev APK (dev.alessioc42.passcatcher.dev, isolated dev key)
./test-android.sh --require-device  # Android instrumentation tests (9/9)
./scripts/verify_reproducible.sh # Clean-build SHA-256 reproducibility check
./scripts/release.sh             # Full release gate (requires external release keystore)
```

Release builds require `PASSCATCHER_KEYSTORE`, `PASSCATCHER_PASS_FILE` (or `PASSCATCHER_KEY_PASS`), and `PASSCATCHER_EXPECTED_CERT_SHA256` pointing outside the repo.

**Current status (`v1.8.0` / code `9`):** Host tests, reproducible release builds, API 36 emulator instrumentation (9/9), and live end-to-end Tutu `0.1.26` handoff tests pass. Physical GrapheneOS device instrumentation has not been run yet (`liveDeviceInstrumentation: false`).
