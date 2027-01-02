<p align="center">
  <img src="docs/app-icon.png" width="88" height="88" alt="PassCatcher icon">
</p>

<h1 align="center">PassCatcher</h1>

<p align="center">
  Offline-first Android wallet pass interceptor, viewer, and optional <strong><a href="https://tutu.is">Tutu Wallet</a> companion</strong> for GrapheneOS and Android—no Apple Wallet or Google Wallet required.
</p>

- **Minimal:** Pure Java + Android SDK, zero runtime dependencies, Android 12 or later (`minSdk 31`, `targetSdk 36`).
- **Private:** `INTERNET`-only permission (revocable for offline use), AES-256-GCM storage, `FLAG_SECURE` on by default, no backups, no outgoing cleartext HTTP, redacted URLs, EN/DE UI.
- **Tutu companion:** Forwards `.pkpass`, `.pkpasses`, `.espass`, and static Google Wallet JWTs directly into verified Tutu (`is.tutu.app`) with **zero clicks in PassCatcher**.

<p align="center">
  <img src="docs/screenshots/settings-browser-demo.gif" width="280" alt="Enabling Google Wallet links, choosing Tutu only in PassCatcher, and adding a demo ticket from the browser to Tutu Wallet">
</p>

## Supported links &amp; route registry

All supported HTTPS domains and path rules live in a single source of truth: **[hosts.json](hosts.json)**. At build time, [scripts/generate_hosts.py](scripts/generate_hosts.py) validates the registry and generates:

1. Isolated `<intent-filter>` entries in `AndroidManifest.xml` (so Android only intercepts matching paths and other pages stay in your browser).
2. `GeneratedHosts.java` for compile-time-checked runtime routing and fetch allowlisting.
3. The human-readable [supported domains table](docs/hosts.md).

Android enables links **per domain**, while PassCatcher enforces the configured **path rules** both at tap time and at runtime. Sharing or pasting any other HTTPS link still works after an explicit confirmation prompt.

### Adding a new domain (PR checklist)

1. Add an entry to [hosts.json](hosts.json) (keep it narrow — use a dedicated pass subdomain or tight path rule):

   ```json
   {"host": "tickets.example.com", "pathSuffix": ".pkpass", "handler": "direct"}
   ```

   - Use a lowercase exact DNS `host` and one case-sensitive rule (`path`, `pathPrefix`, or `pathSuffix`).
   - `direct` routes fetch without the initial prompt, do not follow HTML links, and require confirmation for redirects outside registered direct routes or to another origin.
   - Only dedicated PassKit hosts may use `"anyPath": true`. Complex provider protocols (`airship`, `passkit`, `google`, `samsung`, `huawei`) stay handwritten in Java.
2. Regenerate the docs table: `python3 scripts/generate_hosts.py --write-docs`
3. Verify everything passes: `./test.sh` (includes registry validation and manifest/doc parity checks)
4. Commit **`hosts.json`** and **`docs/hosts.md`** together — generated manifest filters and `GeneratedHosts.java` live only in `build/` and should not be committed.

New domains take effect after an app update; users see the updated count right away in the links bar at the bottom of the start page and can enable the new domain in Android's *Open by default* settings.

## Support Matrix

| Format / Platform | Support | Offline | Barcodes | Notes |
|---|---|---|---|---|
| **Apple `.pkpass` / `.pkpasses`** | Full | Local/Share | QR, Code 128 | Bundles of up to 50 tickets. Manual `webServiceURL` poll. Signatures not verified. |
| **Apple `.order`** | Metadata | Yes | — | Manual order polling; not forwarded to Tutu. |
| **PassAndroid `.espass`** | Full | Yes | QR, Code 128 | Unsupported barcode types show raw text. |
| **Google Wallet Save JWT** (inline) | Full | Yes | QR, Code 128, rotating TOTP | All 7 object types (max 50/JWT). Thin ID-only JWTs & `initialRotatingBarcodeValues` unsupported. |
| **Airship / PassKit links** | Full | Needs HTTPS | Via pass | Uses `User-Agent: iPhone` to fetch `.pkpass` directly. |
| **Generic HTTPS landing pages** | Best-effort | Needs HTTPS | Via pass | Always confirms before fetching; cannot bypass logins or JS. |
| **Samsung / Huawei links** | Read-only | Yes | None | Vendor-encrypted payloads; outer metadata/JWE header only. |
| **In-app SDKs / NFC / payments / car keys** | None | — | — | No `PayClient`, Smart Tap, Apple VAS, EMV, or HCE. |

**Built-in barcodes:** QR Code (V1–20, ECC M/L, whitelisted ECI) and Code 128 (Sets B & C). Aztec, PDF417, Data Matrix, and EAN/UPC are not rendered locally—if a pass has a QR/Code 128 fallback it uses that, otherwise it shows the static value or offers **Show barcode value** below the alternate label. *(Tutu renders Aztec & PDF417 natively when forwarded.)*

**Limits:** No issuer signature verification (PKCS#7/JWS), no explicit system HTTP proxy support, and JSON exports are unencrypted plaintext. See [CAPABILITIES.md](CAPABILITIES.md) for full technical bounds.

**Google group tickets** share one original link. Revealing or copying it can give someone access to every ticket in the group. Deleting any ticket removes that link and disables provider refresh for the remaining tickets. You can still open them offline.

**The links bar** at the bottom shows whether wallet links open in PassCatcher. Tap it to unfold the Android settings for the supported domains and, if installed, for Google Play services. **The field** at the top takes a link, a file or a pass from your browser, and shows progress, questions and results in place. Privacy and Help are in the **⋮** menu. You can share a pass without setting up automatic links. Drafts survive rotation in memory and disappear when Android ends the process.

## Tutu Companion Mode

Tutu accepts `.pkpass`/`.pkpasses` files but does not handle wallet URLs, Google JWTs, or `.espass`. While Tutu is installed, a sentence below the field says where passes go. Tap **Change** to choose **PassCatcher only**, **Both apps**, or **Tutu only** (saves no copy in PassCatcher).

| Pass Type | Behavior | Clicks |
|---|---|---|
| Single `.pkpass` up to 10 MiB | Original archive preserved byte-for-byte | **0** (`Pass added` in Tutu) |
| Single static Google JWT / `.espass` | Converted to unsigned `.pkpass` (keeps QR, Aztec, PDF417, Code 128) | **0** (`Pass added` in Tutu) |
| Multi-pass `.pkpasses` / multi-object JWT | Packed as `.pkpasses` bundle | **1** (`Add passes` in Tutu) |
| Rotating TOTP / thin JWT / Samsung / Huawei / `.order` | Kept in PassCatcher | — |

PassCatcher keeps tickets local if conversion would lose a barcode or an expired or inactive status.
Original archives over the forwarding limit also stay local. You can save the original from the pass details.
Pending pass-through handoffs stay in memory across rotation and backgrounding. A failed
launch offers Retry or Discard. Android can reclaim that memory if it kills the process.
Opening Tutu does not confirm that Tutu finished importing the pass.

Auto-forward pins Tutu's official signing certificate (`is.tutu.app`, legacy `is.walt.app`) and streams staged bytes from memory over a non-exported `ContentProvider`.

## Browser Companion

A browser extension opens wallet passes on your computer, like a PDF viewer, and sends them to PassCatcher over your local network. There is no cloud service and no helper program. It needs PassCatcher 1.10.0 or later and is not in the browser stores yet.

1. In PassCatcher, tap the computer icon in the field, or open **⋮ → Receive from browser**. The app shows its address and a one-time code.
2. The extension opens a page after you install it. Enter both there. You do this once per browser.
3. Click a pass on any website. It opens in the extension with its most important fields. Click the blurred code to show it. Choose **Send to** your phone.
4. PassCatcher shows the title and issuer. The pass is saved only after you tap **Import**.

To open passes without further questions, do this once:

- **Firefox:** choose **Allow all websites** in the extension. It then opens every pass directly, also from links that work only once. Otherwise it asks once per website.
- **Chrome and other Chromium browsers:** turn on **Allow access to file URLs** in the extension's details. The extension then reads each downloaded pass. Otherwise it asks for access to the website and downloads the pass a second time. If the link works only once, you choose the downloaded file yourself.

PassCatcher listens only while that screen is open, for at most 5 minutes. Both devices must be on the same Wi-Fi, hotspot or VPN such as Tailscale, NetBird or WireGuard. If the phone has several addresses, tap the one your computer can reach. Guest networks and always-on VPNs often block the connection. See [the protocol](docs/companion-protocol.md) and [the limits](CAPABILITIES.md#6-browser-companion).

To try it, install the app from `./build.sh` and run `./run-browser.sh` or `./run-browser.sh firefox`. It opens a browser with its own profile, the extension pinned to the toolbar, and a [test page](website/README.md#test-page) with made-up passes for the extension and the app. To load it into your own browser, run `python3 scripts/build_extension.py`, then load `build/extension/chromium` under `chrome://extensions` (**Load unpacked**) or `build/extension/firefox/manifest.json` under `about:debugging` (**Load Temporary Add-on**).

## Android / GrapheneOS Setup

Google Play Services holds verified ownership of `pay.google.com` / `pay.sandbox.google.com`, and Android only lets you toggle **Open supported links** all-or-nothing per app.

- **Option A — One-tap `pay.google.com` interception (recommended):** Turn **Open supported links** **OFF** for **Google Play services** (and Google Wallet if installed), then add `pay.google.com` / `pay.sandbox.google.com` under PassCatcher's **links bar → Supported links → Add link**.
- **Option B — Disable nothing:** Keep Play Services' toggle **ON**. Enable PassCatcher's non-Google domains in the **links bar** (*Open by default*), and use **Share → PassCatcher** for `pay.google.com` links.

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
./test-android.sh --require-device  # Android instrumentation tests (10/10)
./test-companion.sh              # Browser companion: protocol, attacks and extension (needs Node)
./test-companion.sh --emulator   # Companion against the installed dev app on an emulator
./test-companion-browser.sh      # Built extension in headless Chromium and Firefox (needs both and openssl)
./test-companion-browser.sh --emulator  # From both browsers into the installed dev app on an emulator
./scripts/verify_reproducible.sh # Clean-build SHA-256 reproducibility check
./scripts/release.sh             # Full release gate (requires external release keystore)
```

Release builds require `PASSCATCHER_KEYSTORE`, `PASSCATCHER_PASS_FILE` (or `PASSCATCHER_KEY_PASS`), and `PASSCATCHER_EXPECTED_CERT_SHA256` pointing outside the repo.

### Publish a release

Start on a clean local `main` with the signing environment above, an ADB device or emulator, Node 24, npm, curl, openssl, Chromium, Firefox and an authenticated GitHub CLI. Commit the app changes locally first. Run `./scripts/publish.sh X.Y.Z` with the intended version. Optionally set `RELEASE_NOTES_FILE` to a Markdown file outside the repository.

The publisher increments the version code once per new version, runs the full release gate, builds the site and commits the version and download metadata. It pushes the tag, publishes the signed APK and verifies its public SHA-256 before pushing `main` for Cloudflare. Last, it submits the browser extension to the stores that are [set up](store/README.md). It never replaces an existing release asset. After a publication interruption, rerun with the same version from the clean release commit.

**Current status (`v1.10.0` / code `14`):** All 1348 host assertions passed. Two clean release builds produced identical APKs, and all 10 instrumentation tests passed on an Android 16 (API 36) emulator. Physical GrapheneOS device instrumentation has not been run yet (`liveDeviceInstrumentation: false`).

**Browser companion:** 1348 host assertions, 74 protocol and extension tests, 37 tests in headless Chromium and Firefox, all 10 instrumentation tests and the complete path from both browsers into the app passed. Android tests ran on an API 36 emulator. On a physical phone, receiving was tried by hand with GrapheneOS, over a NetBird VPN and over a hotspot.

The release also has `PassCatcher-Companion-X.Y.Z-chromium-unsigned.zip` and `PassCatcher-Companion-X.Y.Z-firefox-unsigned.zip`. These are the packages for the stores, not downloads for users: Firefox refuses to install them permanently, and Chromium only loads them unpacked in developer mode.

## License

[GPL-3.0-only](LICENSE). The website is based on a template by Sandoche Adittane under the [MIT license](website/license.txt). Logos of other companies belong to their owners.
