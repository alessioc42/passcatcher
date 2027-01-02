# AGENTS.md

Development guide for **PassCatcher** (`dev.alessioc42.passcatcher`, dev: `dev.alessioc42.passcatcher.dev`), a zero-dependency, offline-first Android wallet pass interceptor, viewer, and Tutu Wallet companion.

## Quick Reference

- **Current version:** `1.10.0` (`versionCode="14"`). Both `src/main/AndroidManifest.xml` and `src/main/java/dev/alessioc42/passcatcher/AppVersion.java` must match (`build.sh` enforces this).
- **SDK / toolchain:** `minSdk 31`, `targetSdk 36`, Java source/target `--release 11`, Android build-tools `36.1.0`, platform `android-36`, no Gradle/Maven (shell scripts using `aapt2`, `javac`, `d8`, `zipalign`, `apksigner`).
- **HTTPS routes:** Edit `hosts.json` and run `python3 scripts/generate_hosts.py --write-docs`. The build generates the linked manifest and `GeneratedHosts.java` from the registry. Keep the marker in the source manifest.
- **Runtime dependencies:** **None.** Keep the Android app pure Java + Android SDK. Third-party tools (`numpy`, `opencv-python`, `zxing-cpp==3.2.2`) are **host test verifiers only**.
- **Permissions:** Only `android.permission.INTERNET`. Do not add storage, camera, NFC, or other permissions.

## Commands

Run from the repository root:

```bash
# Registry and host unit tests, fixture SHA-256 + generator reproducibility,
# and independent QR (V1-V20 ECC M/L) + Code 128 (Sets B/C) decoding
./test.sh

# Build isolated dev APK (dist/dev/PassCatcher-<ver>-dev.apk, package dev.alessioc42.passcatcher.dev)
./build.sh

# Build dev + androidTest APKs and run instrumentation on attached ADB device/emulator
./test-android.sh --require-device

# Browser companion: extension unit tests, protocol.js against the Java receiver, attacks (needs Node, no browser)
./test-companion.sh
# The same protocol.js against the installed dev app on an emulator (build and install the dev APK first)
./test-companion.sh --emulator
# The built extension in headless Chromium and Firefox against the Java receiver (needs both and openssl)
./test-companion-browser.sh
# From both real browsers into the installed dev app on an emulator
./test-companion-browser.sh --emulator

# Open a visible browser with the extension pinned and the website test page (starts astro dev), profile in build/debug-browser/ (--fresh empties it)
./run-browser.sh [chromium|firefox]

# Build the extension: build/extension/{chromium,firefox}/ and reproducible ZIPs in dist/extension/
python3 scripts/build_extension.py

# Reproducible clean-build check (two release builds with umask 022 vs 077)
./scripts/verify_reproducible.sh

# Full release gate: test.sh -> verify_reproducible.sh -> test-android.sh -> test-companion.sh -> test-companion-browser.sh -> build_extension.py -> build.sh --release -> manifest and website download JSON
./scripts/release.sh                    # add --allow-no-device only for non-release local checks
./scripts/publish.sh X.Y.Z              # Publishes to GitHub, pushes main after public APK verification, submits the extension to the stores
python3 scripts/publish_extension.py status   # Extension versions and reviews in the stores, setup in store/README.md
```

### Installing Host Test Decoder Dependency
```bash
python3 -m pip install --target build/test-python zxing-cpp==3.2.2
```
`test.sh` automatically adds `build/test-python` to `PYTHONPATH` and verifies `cv2`, `numpy`, and `zxingcpp`.

### Build Script Flags
- `build.sh`: `--release`, `--work-dir <dir>`, `--out-dir <dir>`, `--export-classes-dir <dir>`
- `test-android.sh`: `--require-device`
- `scripts/release.sh`: `--allow-no-device`

### Signing Isolation & Environment Variables
Signing credentials **must live outside the repo** (default dir: `${XDG_DATA_HOME:-$HOME/.local/share}/passcatcher-signing`).

- **Dev builds (`./build.sh`):** Auto-create and use `passcatcher-dev-only.jks` + `.dev-only-pass` (alias `passcatcher-dev`), overridden by `PASSCATCHER_DEV_KEYSTORE`, `PASSCATCHER_DEV_PASS_FILE`, `PASSCATCHER_DEV_KEY_ALIAS`. Never reads release env vars.
- **Release builds (`./build.sh --release`):** Require all three:
  - `PASSCATCHER_KEYSTORE` (must be outside repo)
  - `PASSCATCHER_PASS_FILE` (outside repo) or `PASSCATCHER_KEY_PASS`
  - `PASSCATCHER_EXPECTED_CERT_SHA256` (exact 64-hex signer SHA-256)
  - Optional: `PASSCATCHER_KEY_ALIAS` (default `passcatcher`)
- `build.sh` fails closed if a release certificate matches the dev certificate (or if certificate extraction fails) and fails if a legacy `keystore/` directory exists inside the repo.
- `build.sh` rewrites `android:authorities="dev.alessioc42.passcatcher.export"` to `${APP_ID}.export` for dev builds so release and dev APKs can be installed side-by-side.

## Architecture & Source Layout

All app code lives in `src/main/java/dev/alessioc42/passcatcher/`:

- **Entry & UI (programmatic views, no XML layouts):**
  - `MainActivity.java`: launcher, intent receiver (`VIEW` / `SEND`), SAF file picker, import queue listener, overlapping pass list, recovery banner/dialog.
  - `CatchField.java`: the field at the top. Takes a link and shows progress, questions, problems and results in place. Displays only, `PassCatcherApp` keeps the state.
  - `ForwardChoice.java`: the sentence below it and the PassCatcher/both/Tutu choice.
  - `LinksBar.java` / `LinkStatus.java`: the bar at the bottom for supported links and Play services.
  - `TicketView.java`: the ticket card of the list and the pass page. Both share a transition name, so the card grows into the page.
  - `PassDetailActivity.java`: ticket card, bundle Prev/Next nav, fold-out sections (fields, redacted source, archive, lazy JSON, JWT header), SAF JSON export, Apple/refetch update triggers, **Open in Tutu** / share `.pkpass` bar.
  - `PassDetailCoordinator.java`: async store/network operations for detail screen.
  - `PassImageLoader.java`: bounded decoder of the encrypted images. The pass page waits 150 ms for them so the card animation includes them, later ones unfold afterwards.
  - `BarcodePresentationController.java`: dedicated-executor barcode encoding, fullscreen brightness dialog, rotating TOTP refresh scheduling.
  - `UiKit.java`: theme colors, buttons, motion (`EASE`, `SPRING`, `expand`), window insets, `FLAG_SECURE` helpers, contrast helpers.
  - `LocalizedStrings.java`: maps typed enums/errors/sections to `strings.xml` resources.
- **App State & Import Pipeline:**
  - `PassCatcherApp.java`: app-scoped `PassStore`, `PassImportService`, `ioExecutor` (2 threads), `barcodeExecutor` (1 thread), FIFO import queue, rotation-surviving confirmation state.
  - `PassImportService.java`: pure-Java unified import, update, poll, refetch, and optional Tutu handoff orchestration (`HandoffMode`: `NONE`, `SAVE_AND_PACKAGE`, `PASS_THROUGH`).
  - `PassFetcher.java`: HTTPS-only fetcher with DNS resolution + private/reserved IP blocking, pinned-IP connect with issuer-host SNI/hostname verification, explicit proxy rejection, redirect classification, and Apple Web Service URL builder.
- **Parsers & Model:**
  - `WalletUrlParser.java`: URL classification (Google Wallet, Airship, PassKit, Samsung, Huawei, generic HTTPS), HTML `<a href>` extraction, strict JWT base64url decoding.
  - `JwtPassParser.java`: Google Wallet Save JWT (7 object types, class merging, max 50 objects/JWT) and read-only Samsung/Huawei outer metadata parsers.
  - `PkPassParser.java`: Zip-Slip-safe parser for `.pkpass`, `.pkpasses` (max 50), `.order`, and `.espass`; preserves original Apple `.pkpass` bytes in `pass.payload.originalPkpassBytes` for Tutu signature verification.
  - `PassModel.java`: schema v4 model, `PassIdentity`, URL redaction, lifecycle computation, WCAG contrast utilities, persisted collection caps.
  - `MiniJson.java`: pure-Java JSON parser/serializer (lossless integer/decimal precision, depth/size limits).
  - `PassExceptions.java`: typed validation, archive, and HTTP exceptions.
- **Storage & Crypto:**
  - `PassStore.java`: transactional generation-switched filesystem store with crash-recoverable batch journals, legacy plaintext migration (`.migrated-v2`), authoritative cache, shared `.bundles/` sources, and encrypted `archive.pkpass` storage.
  - `StoreCipher.java` & `AndroidKeystoreCipher.java`: AES-256-GCM (`PCE1` envelope) with StrongBox preference and TEE/Software fallback; strict encrypted reads.
- **Barcodes & TOTP:**
  - `BarcodeSymbology.java`: canonical enum and candidate resolver/registry.
  - `QrCodeEncoder.java` / `QrCodeView.java`: ISO/IEC 18004 Byte mode V1–20, ECC M/L, whitelisted ECI charsets, strict reporting charset encoder, integer pixel scaling.
  - `Code128Encoder.java` / `Code128View.java`: ISO/IEC 15417 Sets B & C (max 80 symbols / 160 digits), mod-103 checksum, integer pixel scaling.
  - `TotpGenerator.java`, `RotatingBarcodeSpec.java`, `BarcodeRefreshGuard.java`: RFC 6238 TOTP evaluation and period-boundary expiry clearing.
- **Tutu Companion Integration:**
  - `TutuPassPackager.java`: pure-Java eligibility checker and `.pkpass`/`.pkpasses` packager enforcing `tutu-wallet/passes-android` constraints (256/8192 text caps, surrogate stripping, ISO-8601 UTC `expirationDate`, allowed `messageEncoding`, PNG header/pixel caps, deterministic SHA-1 `manifest.json`, root-level `pass-NN.pkpass` bundles).
  - `PassExportProvider.java`: non-exported, read-only `ContentProvider` streaming staged packages from memory over an OS pipe (128-bit random tokens, 5-min TTL, LRU cap 6, supports `OpenableColumns.DISPLAY_NAME`/`SIZE`).
  - `TutuCompanion.java`: certificate-pinned detector for `is.tutu.app` (`fcfcb7b1…`) and legacy `is.walt.app` (`6c8d5053…`), explicit-package `ACTION_VIEW` launcher (0 clicks for single passes), and share-sheet fallback.

- **Browser Companion (`docs/companion-protocol.md`, `extension/`):**
  - `CompanionCrypto.java`, `CompanionProtocol.java`, `CompanionHttpServer.java`: PCC1 key schedule, session rules and the minimal HTTP server. `extension/lib/protocol.js` is the other half. Change both together with the specification and `src/test/resources/companion/vectors.json`.
  - `CompanionPairings.java`: paired browsers, encrypted under the Keystore alias `passcatcher_companion_v1`.
  - `CompanionReceiver.java`: app-scoped lifecycle. Decides when the phone listens and holds the one waiting pass.
  - `extension/background.js` notices passes and opens `extension/viewer.html`, the only page of the extension: one pass, one main button, no popup. `extension/lib/codes.js` is a port of the app's QR and Code 128 encoders: change both together. The real code may only be in the page after a click. In Firefox it takes passes before they become downloads. `extension/lib/source.js` has the other ways to get a file. `website/src/pages/test-interactions/` lists every case with the expected result. Change these together.
  - In Firefox, requests to the phone and everything with a key must happen in the background page (`extension/lib/bridge.js`): Local Network Access blocks tabs that came from a public website, private windows have no IndexedDB, and a `CryptoKey` cannot be sent between pages.
  - `CompanionPreview.java`, `CompanionNetworks.java`: what the confirmation may show, and which local address to use.
  - `CompanionSheet.java`: receive, pairing and confirmation UI in `MainActivity`. The app can have windows in two tasks: only the sheet that is the receiver's current listener may pause or close it.

### Tests & Scripts
- `src/test/java/dev/alessioc42/passcatcher/PassCatcherTest.java`: standalone host unit tests (no JUnit JAR). Note: `test.sh` compiles an explicit list of Java sources — **if you add a new pure-Java class used by tests, add it to `javac` in `test.sh`.**
- `src/test/resources/fixtures/` + `SHA256SUMS` + `scripts/generate_fixtures.py`: deterministic fixture suite verified on every `test.sh` run. If you intentionally change generated fixtures, regenerate and update `SHA256SUMS`.
- `src/androidTest/java/dev/alessioc42/passcatcher/PassCatcherTestRunner.java`: instrumentation runner targeting **only** `dev.alessioc42.passcatcher.dev`, using isolated Keystore alias `passcatcher_inst_test_v1` and cleaning up created records.
- `scripts/verify_qr.py`: host OpenCV + ZXing-C++ decoder for `--dump-qr` and `--device` instrumentation bitmaps.

## Critical Invariants & Conventions

- **No network leaks on redirects:** Never auto-follow redirects to Google/Samsung/Huawei servers or cross-origin hosts; always pause for user confirmation (`ConfirmationKind`).
- **Explicit proxy fail-closed:** `PassFetcher` rejects non-`DIRECT` proxies because IP-pinned SSRF checks cannot validate the proxy target.
- **No unverified trust claims:** Apple PKCS#7 and Google JWS signatures are **not** verified in PassCatcher; keep the badge and polling warnings intact. Do not forge a `signature` file in `TutuPassPackager`.
- **Tutu eligibility:** Never auto-forward rotating TOTP tickets (Tutu ADR 0006), thin ID-only Google JWTs, Samsung/Huawei encrypted links, or Apple `.order` files — even in Pass-through mode, they must fall back to `SAVED` locally.
- **Privacy defaults:** `FLAG_SECURE` defaults ON for all activities and dialogs; URLs are redacted by default and re-redacted on `onPause()`; copied secrets/URLs set `EXTRA_IS_SENSITIVE`; `allowBackup="false"` and backup exclusions stay enabled.
- **Companion receiver:** Never listen without a visible receive sheet, never import without the user's confirmation, and never show barcode, number or field values there (use `PassModel.safeTitle`, not `title`). Bind to one private address, never `0.0.0.0`.
- **`targetSdk 37` conflict:** Android 17 puts local network access behind a runtime permission. Raising the target SDK breaks the receiver or the INTERNET-only rule, so it needs a decision first.
- **Crash-safe storage:** In `PassStore`, always delete and verify the `.pending` batch journal *before* deleting `.committed`. Never write plaintext files to flash for Tutu handoff (`PassExportProvider` streams from memory).
- **EN/DE string parity:** Keep `src/main/res/values/strings.xml` and `src/main/res/values-de/strings.xml` in exact key and format-specifier parity:
  ```bash
  python3 -c 'import re,xml.etree.ElementTree as ET; g=lambda s:{(e.tag,e.get("name")):sorted(re.findall(r"%[0-9]+\$[sd]","".join(e.itertext()))) for e in ET.parse("src/main/res/values"+s+"/strings.xml").getroot()}; a,b=g(""),g("-de"); assert a==b, set(a)^set(b); print(len(a), "OK")'
  ```
- **Old extensions stay in use:** store reviews take days to weeks, so a new app must keep working with the extension before it. A change of permissions or of the data that leaves the browser also changes `store/`, `website/src/pages/privacy.astro` and `data_collection_permissions` in `extension/manifest.firefox.json`.
- **Keep `README.md` and `CAPABILITIES.md` truthful:** Update version/assertion counts and distinguish emulator instrumentation (`androidInstrumentation: true`) from physical GrapheneOS hardware (`liveDeviceInstrumentation: false` unless actually run on a physical device).

## Known Pitfalls

- **`test.sh` source list:** Adding a pure-Java file imported by `PassCatcherTest` or `PassImportService` requires updating the explicit `javac` list in `test.sh`.
- **Headless emulator GPU:** On this Linux host, Android 15 SwiftShader can crash; `AOSP_-_API_36_-_Android_16` with `-gpu host -no-window` boots cleanly and runs the full 10/10 suite.
- **`file://` vs `content://`:** PassCatcher has no storage permission, so Android scoped storage blocks raw `file:///sdcard/...` intents in tests — use `content://` URIs when testing local file imports.
- **Reproducibility:** `build.sh` pins `LC_ALL=C`, `TZ=UTC`, `SOURCE_DATE_EPOCH=1766400000`, and normalized ZIP timestamps. Avoid introducing timestamps, absolute paths, or nondeterministic iteration orders into generated artifacts.
