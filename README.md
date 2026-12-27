# PassCatcher

**PassCatcher** (`v1.7.0`, `de.passcatcher.app`) is a zero-dependency, offline-first Android pass interceptor, viewer, and optional **Tutu Wallet companion** designed for privacy-hardened devices (such as GrapheneOS) when you do **not** want to use Apple Wallet, Google Wallet, Samsung Wallet, or Huawei Wallet.

It intercepts "Add to Wallet" links and local pass archives, decodes and stores them encrypted on-device (or forwards them automatically with zero clicks directly into **Tutu Wallet**), renders scannable QR and Code 128 barcodes (including live rotating Google Wallet TOTP codes), and exposes a full **Interception Inspector** (HTTP status, redirect chain, archive contents, raw decoded JSON, and unverified headers).

- **Zero third-party Android runtime dependencies** — pure Java + Android SDK (`minSdk 26`, `targetSdk 36`), ABI-independent DEX (~185 KB release APK).
- **Minimal permissions** — declares only `android.permission.INTERNET`, which can be revoked on GrapheneOS for 100% offline use with local pass archives and Google Wallet JWT links.
- **Privacy by default** — AES-256-GCM at-rest encryption via Android Keystore, `FLAG_SECURE` enabled by default across all screens and dialogs, `allowBackup="false"`, cleartext HTTP blocked, redacted URLs by default, sensitive clipboard marking, and explicit confirmation prompts before non-prelisted fetches, bridge unwrapping, cross-origin redirects, polling, or plaintext exports.
- **Localization** — English and German (`values` / `values-de`), including RTL and light/dark theme support.

---

## At a Glance: What PassCatcher Can and Cannot Do

### What It Can Do
- **Open & display local pass archives offline:** Apple Wallet `.pkpass`, multi-pass `.pkpasses` bundles (up to 20 passes with Prev/Next navigation), Apple Order `.order`, and PassAndroid `.espass` archives via file open, **Open file** (SAF picker), or **Share → PassCatcher**.
- **Decode Google Wallet Save links 100% offline:** Intercepts, shares, or pastes `https://pay.google.com/gp/v/save/<JWT>`, `https://pay.sandbox.google.com/gp/v/save/<JWT>`, and raw JWTs; extracts inline objects and matching class defaults across all 7 Google Wallet object types (up to 50 objects per JWT) without ever contacting Google servers.
- **Fetch adaptive `.pkpass` links without Apple/Google Wallet:** Intercepts Airship (`wallet-api.asnapieu.com`, `wallet-api.urbanairship.com`, `reach-api.urbanairship.com`), PassKit (`pskt.io`, `pub1.pskt.io`, `pub2.pskt.io`), WalletPasses bridges (`walletpass.io`, `walletpasses://import/...`), and generic HTTPS landing pages (with user confirmation) using `User-Agent: iPhone` (and `/ios` / `.pkpass` shortcuts) to retrieve the `.pkpass` directly or decode a redirected Google Wallet JWT offline.
- **Render scannable barcodes locally:** Pure-Java ISO/IEC 18004 **QR Code** (Versions 1–20, ECC M/L, whitelisted ECI charsets) and ISO/IEC 15417 **Code 128** (Sets B & C), fullscreen tap-to-enlarge with brightness boost, and live Google Wallet **rotating TOTP barcodes** (`TOTP_SHA1`, plus local RFC 6238 `TOTP_SHA256`/`TOTP_SHA512` and multi-key `parameters[0..7]`) that automatically clear on expiry.
- **Inspect vendor-encrypted links safely:** Offline read-only metadata/header inspection for Samsung Wallet (`a.swallet.link/atw/...`) and Huawei Wallet (`wallet://com.huawei.wallet/...`, regional HTTPS links) without calling vendor servers.
- **Act as a zero-click companion for [Tutu Wallet](https://tutu.is) (`is.tutu.app` / legacy `is.walt.app`):** Automatically forwards intercepted Airship/PassKit/WalletPasses `.pkpass` links (preserving the **byte-exact original Apple-signed archive** so Tutu verifies the Apple issuer signature) and converts static Google Wallet JWTs & `.espass` passes into Tutu-compliant unsigned `.pkpass`/`.pkpasses` archives (including **Aztec** and **PDF417** barcodes, which Tutu renders natively!). Single passes import straight into Tutu with **0 clicks** (optional Pass-through mode keeps PassCatcher empty); multi-pass `.pkpasses` bundles open directly in Tutu's 1-tap "Add passes" confirmation. Rotating TOTP tickets automatically stay in PassCatcher.
- **Explicit, user-triggered updates & media:** Manual **Poll Update** for Apple Wallet / Apple Order `webServiceURL` passes (with identity verification and `If-Modified-Since`), manual **Re-fetch URL** for fetched links, and opt-in **Load hero image (optional HTTPS)**.

### What It Cannot Do
- **Cannot decrypt Samsung Wallet or Huawei Wallet passes:** Their link payloads are JWE-encrypted to Samsung's / Huawei's private keys; PassCatcher can only inspect unencrypted outer parameters and JWE/JWS headers (no ticket fields or barcodes).
- **Cannot resolve "thin" Google Wallet JWTs:** If an issuer's `pay.google.com/gp/v/save/<JWT>` contains only object/class IDs (`{"id": "..."}`) referencing server-side Google Wallet records instead of inline pass data, there is no barcode or field data in the link to decode offline, and PassCatcher does not authenticate to Google Wallet's backend API.
- **Cannot render Google transit `initialRotatingBarcodeValues`:** Pre-provisioned non-TOTP rotating value tables are explicitly detected and reported as unsupported.
- **Cannot intercept in-app proprietary wallet SDK calls:** Passes added strictly via native SDK calls inside an airline/transit/banking app (e.g., Google `PayClient.savePasses()` without a save URL, Samsung Wallet SDK, or login-gated proprietary APIs) never emit an interceptable URL or standard pass file.
- **Cannot emulate NFC / contactless passes or payment cards:** No Apple VAS, Google Smart Tap, MIFARE/DESFire, FeliCa, EMV payment cards, digital IDs, or CCC Digital Car Keys. (If a `.pkpass` contains NFC metadata, it is shown read-only.)
- **Cannot cryptographically verify issuer signatures:** Apple PKCS#7 (`signature` / `manifest.json`) and Google JWS (`RS256`) signatures are **not** verified. Every pass displays a **Signature not verified** badge, and polling prompts warn before sending auth tokens.
- **Cannot render Aztec, PDF417, Data Matrix, EAN-13, EAN-8, or UPC-A barcodes yet:** If a pass provides a supported sibling candidate (QR or Code 128) in Apple `barcodes[]`, PassCatcher uses it; otherwise it displays an explicit unsupported-format notice alongside the raw barcode text.
- **Cannot fetch over an explicit system HTTP proxy:** Outbound HTTPS requests fail closed when Android's `ProxySelector` returns a non-`DIRECT` proxy, because IP-pinned SSRF verification cannot validate the final destination behind an HTTP proxy. (VPNs that route at the network/TUN layer work normally.)

---

## Support Matrix

### 1. Platforms, Link Types & File Formats

| Platform / Format | Support Level | How to Import | Works Offline? | Barcode Rendering | Updates / Polling | Limitations & Notes |
|---|---|---|---|---|---|---|
| **Apple Wallet `.pkpass`** | **Full** | Tap file, **Open file**, **Share**, or HTTPS fetch | Yes | QR, Code 128 | Explicit **Poll Update** (`ApplePass` auth + `If-Modified-Since`) | Localized via text-format `pass.strings`; images, semantics, lifecycle (`voided`/`expirationDate`), and read-only NFC metadata parsed. PKCS#7 signature not verified. Persisted fields capped at 1,024 (full JSON kept in `raw.json`). |
| **Apple Multi-Pass `.pkpasses`** | **Full** | Tap file, **Open file**, **Share**, or HTTPS fetch | Yes | QR, Code 128 | Per-ticket identity-verified updates | Up to **20** nested passes per bundle; atomic batch save; Prev/Next navigation between tickets. |
| **Apple Order `.order`** | **Full (Metadata)** | Tap file, **Open file**, or **Share** | Yes | N/A | Explicit **Poll Update** (`AppleOrder` auth) | Displays `order.json` fields and order `status`. PKCS#7 signature not verified. |
| **PassAndroid `.espass`** | **Full** | Tap file, **Open file**, or **Share** | Yes | QR, Code 128 | No | Parses `main.json` and embedded media. Unsupported barcode types show raw payload + notice. |
| **Google Wallet Save JWT (inline payload)**<br>`pay.google.com/gp/v/save/...`<br>`pay.sandbox.google.com/gp/v/save/...`<br>or raw JWT | **Full** | Link tap*, **Share**, or Paste | **Yes (100% offline)** | Static QR / Code 128 + Live Rotating TOTP (`TOTP_SHA1`, local `TOTP_SHA256`/`TOTP_SHA512`, `parameters[0..7]`) | Re-import only (no Google API client) | Supports all 7 object types (`eventTicketObjects`, `flightObjects`, `loyaltyObjects`, `offerObjects`, `transitObjects`, `giftCardObjects`, `genericObjects`, up to **50** objects/JWT) and merges matching `*Classes` defaults. JWS signature not verified. Optional HTTPS hero images require explicit tap. |
| **Google Wallet Save JWT (thin ID-only / transit rotating table)** | **Unsupported (Detected)** | Link tap*, **Share**, or Paste | N/A | No | No | Thin JWTs carrying only object IDs contain no barcode/fields to extract offline. `initialRotatingBarcodeValues` is explicitly detected and reported as unsupported. |
| **Airship Adaptive / Direct**<br>`wallet-api.asnapieu.com`<br>`wallet-api.urbanairship.com`<br>`reach-api.urbanairship.com` | **Full** | Link tap, **Share**, or Paste | Fetch requires HTTPS | QR, Code 128 (from fetched pass) | Explicit **Re-fetch URL** + Apple polling | Uses `User-Agent: iPhone` + `/ios` shortcut to retrieve `.pkpass`, or decodes a redirected Google Wallet JWT offline without contacting Google. Cross-origin redirects pause for confirmation. |
| **PassKit Adaptive / Direct**<br>`pskt.io`, `pub1.pskt.io`, `pub2.pskt.io` | **Full** | Link tap, **Share**, or Paste | Fetch requires HTTPS | QR, Code 128 | Explicit **Re-fetch URL** | Tries deterministic `.pkpass` suffix shortcut first, then falls back to original URL. |
| **WalletPasses Bridges**<br>`walletpass.io?u=...`, `www.walletpass.io`, `walletpasses://import/...` | **Full (With Confirmation)** | Link tap, **Share**, or Paste | Fetch requires HTTPS | QR, Code 128 | Re-paste / confirm on redirect | Unwraps inner HTTPS target and always asks user confirmation before fetching. |
| **Generic HTTPS Landing Pages** (other WaaS / ticketing sites) | **Best-Effort (With Confirmation)** | **Share** or Paste | Fetch requires HTTPS | Via extracted pass | Via extracted pass | Always asks user confirmation before fetching non-prelisted hosts or following extracted `<a href>` `.pkpass` / wallet links. Cannot bypass login walls or JS-only flows. |
| **Samsung Wallet**<br>`a.swallet.link/atw/...` | **Read-Only Metadata Only** | Link tap, **Share**, or Paste | Yes (100% offline) | **No** (encrypted) | No | Displays outer URL parameters (`cardId`, `certId`, `pdata`) and unverified outer JWE/JWS header. Payload is encrypted for Samsung Wallet's private key. |
| **Huawei Wallet**<br>`wallet://com.huawei.wallet/...`<br>`walletpass-{dre,drcn,drru,dra}.cloud.huawei.com` | **Read-Only Metadata Only** | Link tap, **Share**, or Paste | Yes (100% offline) | **No** (encrypted) | No | Displays unverified outer JWE protected header (`alg`, `enc`, `kid`). Payload is encrypted for Huawei Wallet's private key. |
| **Native In-App Wallet SDKs** (Google `PayClient`, Samsung SDK, proprietary airline/transit apps) | **Not Supported** | N/A | N/A | No | No | No interceptable URL or standard file is exposed to other Android apps. |
| **NFC / Contactless / Payment / Digital Keys** (EMV, Apple VAS, Google Smart Tap, MIFARE, FeliCa, CCC Car Keys) | **Not Supported** | N/A | N/A | No | No | Zero NFC / Host Card Emulation (HCE) support. |

*\*One-tap interception of `pay.google.com` / `pay.sandbox.google.com` requires disabling Google Play Services' link handling (see [Android / GrapheneOS Setup](#android--grapheneos-setup-what-to-disable--what-you-lose)). **Share → PassCatcher** and paste work without disabling anything.*

---

### 2. Barcode Symbology Support

| Symbology | Supported? | Specification & Limits | Behavior on Edge Cases / Unsupported Inputs |
|---|---|---|---|
| **QR Code** | **Yes** | ISO/IEC 18004 Byte mode, **Versions 1–20** (up to **666 bytes** at ECC M or **858 bytes** at ECC L, reduced by ECI header overhead), integer pixel scaling (`>= 1 px/module`), 4-module quiet zone. Whitelisted ECI charsets: `UTF-8` (ECI 26), `ISO-8859-1` (ECI 3), `ISO-8859-2` (ECI 4), `ISO-8859-15` (ECI 17), `Shift_JIS` (ECI 20), `windows-1252` (ECI 23), `US-ASCII` (ECI 27). | Strict reporting charset encoder — never silently replaces unmappable characters with `?`. Rejects unsupported charsets/lengths explicitly; warns if screen is too narrow to render `>= 1 px/module`. Rotating TOTP periods accept whole milliseconds from `1,000` to `86,400,000` (default `30,000 ms`) and immediately hide expired codes at the period boundary. |
| **Code 128** | **Yes** | ISO/IEC 15417 **Code Sets B & C** (printable ASCII `0x20`–`0x7E`, up to **80** data/switch symbols or up to **160** decimal digits via Set C numeric pairs), modulo-103 check digit, integer scaling (`>= 1 px/module`), 10-module quiet zones. | Explicitly reports non-ASCII characters, length overflow, or narrow-screen warnings (with rotate-to-landscape guidance in fullscreen). |
| **Aztec, PDF417, Data Matrix, EAN-13, EAN-8, UPC-A** | **No** | Pluggable abstraction exists in `BarcodeSymbology`, but encoders are not bundled. | Respects issuer `barcodes[]` priority; if a supported sibling candidate (QR or Code 128) is present, renders that candidate. Otherwise displays an explicit unsupported-format notice + raw payload text. |

---

### 3. Security, Privacy & Resource Boundaries

| Area | What PassCatcher Does | What PassCatcher Does **Not** Do |
|---|---|---|
| **At-rest storage** | Encrypts `meta.json`, `raw.json`, shared multi-object JWT sources, and cached images with Android Keystore AES-256-GCM (`PCE1` envelope), preferring StrongBox when available and falling back to TEE / Software; background migration + strict encrypted reads; preserves unreadable records for safe user inspection/recovery. | Does not guarantee hardware-backed StrongBox on devices without it (security level depends on device hardware). Exported JSON files via SAF **Export** are **unencrypted plaintext** (confirmed before writing). |
| **Screen, clipboard & URLs** | Enables `FLAG_SECURE` by default (per-session toggleable via **Privacy: ON/OFF**), redacts full URLs to `scheme://host[:port]` (+ known prefix) and automatically re-redacts on `onPause()`, disables personalized IME learning on paste input, marks copied secrets/URLs sensitive (`EXTRA_IS_SENSITIVE`), and caps clipboard writes below Android Binder IPC limits. | Does not prevent a user from manually disabling **Privacy: ON** or pasting copied secrets into third-party apps. |
| **Networking & SSRF** | HTTPS-only (`cleartextTrafficPermitted="false"`), resolves DNS and rejects private/loopback/link-local/reserved IPs, connects to the validated numeric IP while verifying TLS SNI + hostname against the original issuer host, caps downloads at **10 MB** (images **2 MB**) and **5** redirects, pauses for confirmation on cross-origin redirects, and never follows redirects to Google/Samsung/Huawei servers. | Does **not** work through explicit system HTTP proxies (fails closed). Does **not** verify Apple PKCS#7 or Google JWS issuer signatures. |
| **Archive & backup limits** | Zip-Slip protected; max **128** entries, **4 MB** per entry, **20 MB** total decompressed size, **20** passes per `.pkpasses`, **50** objects per Google JWT; `allowBackup="false"` and cloud/device-transfer exclusions set in `data_extraction_rules.xml`. | Oversized or deeply nested archives are rejected rather than truncated. |

---

## Tutu Wallet Companion Mode

[Tutu](https://tutu.is) (`is.tutu.app`, open-source pass kernel at [`tutu-wallet/passes-android`](https://github.com/tutu-wallet/passes-android)) accepts `.pkpass` and `.pkpasses` files via `ACTION_VIEW` / `ACTION_SEND`, but intentionally does **not** register HTTPS link filters (`wallet-api.asnapieu.com`, `pay.google.com`, `pub1.pskt.io`, `walletpass.io`), does **not** decode Google Wallet JWTs, and does **not** open `.espass` files. PassCatcher bridges that gap as a verified companion app:

| Intercepted Pass Type | Handoff to Tutu | Clicks Required | Signature / Barcode Behavior in Tutu |
|---|---|---|---|
| **Single `.pkpass`** (Airship, PassKit, WalletPasses, generic HTTPS, local) | **Automatic (0 clicks in PassCatcher)** | **0 clicks total** (Tutu saves directly and shows `Pass added`) | Original `.pkpass` bytes preserved verbatim — Tutu verifies the real Apple PKCS#7 signature (`Verified Apple issuer` when Apple-signed). |
| **Static Google Wallet Save JWT (single pass)** or **`.espass`** | **Automatic (0 clicks in PassCatcher)** | **0 clicks total** (`Pass added` in Tutu) | Synthesized into a strictly compliant unsigned `.pkpass` (`pass.json` + SHA-1 `manifest.json` + validated PNGs, shown as `Unverified, no signature`). Preserves **QR, Aztec, PDF417, and Code 128** so Tutu renders all four natively. |
| **Multi-pass `.pkpasses`** or **multi-object static Google Wallet JWT** | **Automatic (0 clicks in PassCatcher)** | **1 tap in Tutu** (`Add passes` bundle confirmation) | Packed as root-level `pass-NN.pkpass` entries in `.pkpasses` (preserving original Apple signatures on genuine `.pkpass` members). |
| **Rotating TOTP Google Wallet ticket** | **Blocked — stays in PassCatcher** | N/A | Tutu supports static passes only (Tutu ADR 0006). PassCatcher saves and renders the live rotating TOTP locally even when Pass-through mode is enabled. |
| **Thin ID-only Google JWT / Samsung / Huawei encrypted / Apple `.order`** | **Blocked — stays in PassCatcher** | N/A | Shown in PassCatcher's inspector with an explicit notice; never dumped as a broken card into Tutu. |

### Companion Security & Setup
- **Signer certificate pinning:** PassCatcher verifies the installed `is.tutu.app` signing certificate against Tutu's published SHA-256 fingerprint (`fcfcb7b1cdc05133175381310ddb408647afbb0adfe1281efd4bcb589cd35ad8`; legacy Walt `is.walt.app`: `6c8d5053eb9d0a4a8472ca7d92f2529efba94c24e4901d99d16bb85a79346499`) before allowing automatic handoff. If an unexpected signer squats on the package name, auto-forward is blocked.
- **Zero plaintext on disk during handoff:** `PassExportProvider` (`android:exported="false"`, `android:grantUriPermissions="true"`) streams staged `.pkpass`/`.pkpasses` bytes directly from a bounded in-memory token map (128-bit random token, 5-minute TTL) over an OS pipe.
- **How to enable:** Install Tutu from `tutu.is/downloads`, open PassCatcher, tap **Tutu Companion**, and enable **Auto-forward intercepted passes directly to Tutu** (plus optionally **Pass-through mode** to avoid keeping duplicate copies in PassCatcher). You can also send any previously stored pass manually via **Open in Tutu** (or **Open all N tickets in Tutu**) on the pass detail screen.

---

## Android / GrapheneOS Setup: What to Disable & What You Lose

### Why Android Does Not Automatically Send `pay.google.com` Links to PassCatcher

On Android 12+ and GrapheneOS, HTTPS **App Links** are verified via the domain's `/.well-known/assetlinks.json`. Google owns `pay.google.com` and `pay.sandbox.google.com` and verifies them for **Google Play Services** (and **Google Wallet**, if installed). Because PassCatcher cannot be listed in Google's `assetlinks.json`, Android automatically routes tapped `pay.google.com` links to Google Play Services unless you change link-handling settings.

Crucially, Android's **Open supported links** setting is **all-or-nothing per app**: you cannot turn off *only* `pay.google.com` inside Google Play Services while keeping its other verified links active.

---

### Option A vs. Option B: Choose Your Trade-Off

| Mode | What You Disable | What You Enable in PassCatcher | How `pay.google.com` Links Work | What You Lose |
|---|---|---|---|---|
| **Option A: Disable Nothing (Zero-loss, recommended if you rely on Play Services links)** | **Nothing** — keep Google Play Services' *Open supported links* **ON**. | Open PassCatcher → tap **Links** (or *Settings → Apps → PassCatcher → Open by default → Add link*) and check non-Google wallet domains (`wallet-api.asnapieu.com`, `pub1.pskt.io`, `walletpass.io`, etc.). | Long-press the link → **Share → PassCatcher**, or copy & paste it into PassCatcher. (Airship/PassKit links still open directly in PassCatcher.) | **Nothing** — just one extra tap (Share) for `pay.google.com` links. |
| **Option B: One-Tap `pay.google.com` Interception** | Disable **Open supported links** for **Google Play Services** (and for **Google Wallet** if installed). | Open PassCatcher → **Links** → *Add link* → check `pay.google.com`, `pay.sandbox.google.com`, and the other wallet domains you want. | Tapping `pay.google.com/gp/v/save/...` opens directly in PassCatcher. | Auto-opening of **all 29 verified links** owned by Google Play Services (detailed below). |

> **Local file tip (`.pkpass`, `.pkpasses`, `.espass`, `.order`):** Many Android file managers and mail apps pass opaque `content://` URIs without a visible filename extension or with generic MIME types (`application/octet-stream`, `application/zip`). If tapping a file does not offer PassCatcher, use **Open file** inside PassCatcher or **Share → PassCatcher**.

> **GrapheneOS Network permission tip:** If you only use local pass archives and offline Google Wallet JWT links, you can revoke **Network** permission for PassCatcher in *Settings → Apps → PassCatcher → Permissions*. You only need Network permission when fetching remote Airship/PassKit/WalletPasses/landing-page URLs, polling Apple `webServiceURL` updates, or loading optional hero images.

---

### Step-by-Step for Option B (Direct Tap Interception)

1. **Disable Google Play Services' verified link interception:**
   - Go to **Settings → Apps → Google Play services → Open by default**.
   - Toggle **Open supported links** to **OFF**.
2. **If Google Wallet is installed, disable its link interception too:**
   - Go to **Settings → Apps → Google Wallet → Open by default** → toggle **Open supported links** to **OFF**.
   - *(On Samsung or Huawei stock ROMs, Samsung Wallet / Huawei Wallet similarly claim `a.swallet.link` and `walletpass-*.cloud.huawei.com`.)*
3. **Enable PassCatcher's supported links:**
   - Open PassCatcher and tap **Links** (or go to **Settings → Apps → PassCatcher → Open by default**).
   - Ensure **Open supported links** is **ON**, tap **Add link**, and select `pay.google.com`, `pay.sandbox.google.com`, and any other supported domains you want PassCatcher to catch directly (`wallet-api.asnapieu.com`, `wallet-api.urbanairship.com`, `reach-api.urbanairship.com`, `pskt.io`, `pub1.pskt.io`, `pub2.pskt.io`, `walletpass.io`, `www.walletpass.io`, `a.swallet.link`, `walletpass-*.cloud.huawei.com`).

---

### What Will Be Lost When Disabling "Open supported links" on Google Play Services

Disabling **Open supported links** for Google Play Services does **not** disable Play Services itself: background APIs, FCM push notifications, in-app sign-ins, Play Store, and features launched directly inside apps continue to work.

What changes is that **tapping HTTPS URLs for all 29 verified domains** (observed on GrapheneOS with Sandboxed Google Play) in a browser, email, chat app, or QR scanner will **open in your web browser** instead of jumping automatically into Google Play Services' native UI.

| Feature Group | Affected Verified Domains (29 Total) | What Is Lost When Disabled | Practical Impact & Workaround |
|---|---|---|---|
| **Google Wallet / Pay & Cross-Platform Wallet Sharing** (9) | `pay.google.com`<br>`pay.sandbox.google.com`<br>`wallet.google.com`<br>`walletshare.googleapis.com`<br>`staging-walletshare.sandbox.googleapis.com`<br>`wallet.apple.com`<br>`wallet.apple.com.cn`<br>`cert-wallet.apple.com`<br>`cert-wallet.apple.com.cn` | Tapping Google Pay / Google Wallet web links or cross-platform Apple-to-Android wallet/key share links will no longer jump directly into Play Services' Wallet handler. | **Intended** for `pay.google.com` / `pay.sandbox.google.com` so PassCatcher can intercept them. If you still use Google Wallet for payment cards, opening the Wallet app directly still works; `wallet.google.com` links open in your browser instead. |
| **Digital Car Keys** (5) | `digitalkeypairing.org`<br>`dk-fleet-us-e2e.bmw.com`<br>`dk-fleet-emea-e2e.bmw.com`<br>`relay.thinkey-server.com`<br>`pkl-rls-e.westeurope.cloudapp.azure.com` | One-tap CCC Digital Car Key pairing and accepting shared car keys from automaker emails/SMS (e.g., BMW / ThinKey) will not auto-launch Play Services' car-key wizard. | **High** if you pair or receive shared Digital Car Keys via links (temporarily re-enable the toggle when pairing); **None** if you don't use Digital Car Keys. Already-paired keys are unaffected. |
| **Quick Share / Nearby & QR Sharing** (4) | `quickshare.google`<br>`near.by`<br>`qr.quickshare.samsungcloud.com`<br>`qr.google` | Scanning a Quick Share QR code (including Samsung Quick Share QR links) or tapping `near.by` / `qr.google` links opens in the browser instead of triggering Play Services' Quick Share / Nearby receiver directly. | **Medium** if you scan Quick Share QR codes often. Initiating Quick Share from Android's Quick Settings tile or Share sheet still works normally. |
| **eSIM Setup, Find My Device & Device Setup** (4) | `esimsetup.android.com`<br>`find-my.googleapis.com`<br>`www.android.com`<br>`gds.google.com` | Carrier eSIM deep-link activations (`esimsetup.android.com`), Find My Device share/tracker links (`find-my.googleapis.com`), and Google Device Setup / Fast Pair web handoffs (`gds.google.com`, `www.android.com`) open in the browser instead of native Play Services setup flows. | **Low–Medium.** You can still install eSIMs via *Settings → Network & internet → SIMs* (scanning the carrier's `LPA:` QR code directly) and use Find My Device from its app or browser. |
| **Google Account, Family Link, Google One, Enterprise & Short Links** (7) | `account.google.com`<br>`families.google.com`<br>`one.google.com`<br>`enterprise.google.com`<br>`recaptcha.google.com`<br>`recaptcha.net`<br>`g.co` | Links to Google Account security/recovery, Family Link invites, Google One pages, Android Enterprise enrollment links, reCAPTCHA links, and `g.co/...` short links (help pages, passkey/2FA/device prompts) open in your web browser instead of jumping straight into Play Services' native dialogs. | **Low** for most users — `account.google.com`, `one.google.com`, `families.google.com`, and `g.co` work in a browser. Only specialized native deep-link flows (such as Family Link or Enterprise enrollment links) may require temporarily re-enabling the toggle. In-app/web reCAPTCHA widgets continue working normally. |

---

## Building, Testing & Verification

### Prerequisites
- **JDK 11+** (`javac`, `java`, `keytool`)
- **Android SDK** (`ANDROID_SDK_ROOT` / `ANDROID_HOME`, Platform `android-36`, Build Tools `36.1.0`, `adb`)
- **Python 3** with `numpy`, `opencv-python`, and `zxing-cpp==3.2.2` (**host test verification only** — never bundled into the APK):
  ```bash
  python3 -m pip install --target build/test-python zxing-cpp==3.2.2
  ```

### Commands

```bash
# 1. Host unit tests (638 assertions), fixture SHA-256 & generator reproducibility,
#    and independent QR (V1-V20, ECC M+L) + Code 128 (Set B+C) decode verification
./test.sh

# 2. Isolated development APK (package: de.passcatcher.app.dev, isolated dev-only keystore)
./build.sh

# 3. Android instrumentation tests (builds dev + androidTest APKs and runs on attached ADB device/emulator)
./test-android.sh --require-device

# 4. Signed release APK (package: de.passcatcher.app)
#    Requires an external release keystore (outside the repo) distinct from the dev keystore:
export PASSCATCHER_KEYSTORE=/path/outside/repo/passcatcher-release.jks
export PASSCATCHER_PASS_FILE=/path/outside/repo/.releasepass   # or PASSCATCHER_KEY_PASS
export PASSCATCHER_EXPECTED_CERT_SHA256=<64-hex-sha256>
./build.sh --release

# 5. Reproducible release build check (two independent clean builds with different umasks)
./scripts/verify_reproducible.sh

# 6. Full release pipeline (host tests + reproducibility + instrumentation + signed release + manifest)
./scripts/release.sh
```

### Current Release Verification Status (`v1.7.0` / `versionCode 8`)

Recorded in `dist/release/PassCatcher-1.7.0-release.manifest.json`:

| Verification Gate | Status | Notes |
|---|---|---|
| Host unit tests, fixture SHA-256 & barcode decoders (`./test.sh`) | **Passed** | 682 assertions (including original `.pkpass` preservation, Tutu `.pkpass`/`.pkpasses` synthesis, pass-through mode, and rotating/thin/encrypted/order blocks); QR V1–V20 (M & L, scales 2 & 6) + Code 128 (Set B & C) decoded independently. |
| Reproducible release clean builds (`scripts/verify_reproducible.sh`) | **Passed** | Identical SHA-256 across independent clean builds (`umask 022` vs. `umask 077`); release signing rejects matching dev keys. |
| Android instrumentation (`./test-android.sh --require-device`) | **Passed (Emulator, API 36)** | 9/9 checks passed (including `PassExportProvider` streaming & read-only enforcement, verified `is.tutu.app` detection, Activity recreation, independent decode of rendered Android QR & Code 128 bitmaps, URL re-redaction on pause, and fullscreen `FLAG_SECURE`). |
| Live Tutu (`is.tutu.app` v0.1.26) end-to-end handoff | **Passed (Emulator, API 36)** | Verified 0-click single Google Wallet JWT (Aztec) import (`Pass added` in Tutu, empty PassCatcher store in pass-through mode), multi-object `.pkpasses` (QR + PDF417) bundle handoff (`Add these passes?`), and rotating TOTP fallback staying in PassCatcher. |
| Physical GrapheneOS device instrumentation | **Not yet run** | `liveDeviceInstrumentation: false` in the release manifest — repeat `./test-android.sh --require-device` on target hardware (e.g., Pixel 10a running GrapheneOS) before broad distribution. |

---

## Further Documentation

- See [CAPABILITIES.md](CAPABILITIES.md) for the concise technical capability sheet, fixture provenance, and exact runtime constraints.
