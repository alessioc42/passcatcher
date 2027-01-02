# PassCatcher Companion: plan

Send a wallet pass from a desktop browser to PassCatcher on a phone in the same network. No cloud, no account, no desktop helper, and no runtime dependency on either side.

Status: revised after one external review and the owner's decisions (sections 10 and 11). Phases 1 to 4 are implemented, and so are the documentation, the website and the release scripts of phase 6. Phase 5 and the first submission to the stores are open. Branch: `feature/browser-companion`.

## 1. What we are building

1. On the phone, the user opens **Receive from browser**. PassCatcher listens on the Wi-Fi address and shows it, for example `192.168.1.20:47837`.
2. First time only: the user types that address and a one-time code from the phone into the extension.
3. The browser downloads a pass, or the user right-clicks a link. It opens in the extension's viewer, a page in a tab, with one button to send it. With several paired phones the user can change the phone there.
4. If the phone is not reachable, the extension waits and sends once the user opens the receive screen. The tab must stay open for that.
5. The phone shows who sent the pass, its title and its issuer, and asks **Import** or **Decline**.
6. After **Import**, the pass runs through the existing import path, including Tutu forwarding.

### In scope for v1

- Chromium and Firefox desktop extensions.
- Pass files recognised by content type or URL ending, and any link the user sends by right-click.
- Several paired phones per browser and several paired browsers per phone (maximum 8).
- English and German on both sides.

### Out of scope for v1

| Item | Reason |
|---|---|
| Post-quantum key exchange | Needs a dependency. The protocol is versioned so it can be added (section 4.6). |
| Automatic discovery (mDNS) | Extensions have no multicast API. A subnet sweep would look like a port scan. |
| Receiving in the background | Needs a foreground service and a notification permission, and Android blocks background activity launches. |
| Extension on the phone itself | Separate phase with its own feasibility gate (section 8, phase 5). |
| Scanning pages for wallet buttons, provider-specific rules | Simple catch rules come first (section 6.2). |
| IPv6 | IPv4 private addresses cover the target networks. Revisit on demand. |

## 2. Fixed constraints

These come from `AGENTS.md` and do not change:

- Zero runtime dependencies. The extension also ships no third-party code and needs no bundler.
- `INTERNET` is the only Android permission.
- `minSdk 31`, `targetSdk 36`, Java 11, shell build, reproducible output.
- `PassFetcher` keeps its private-address blocking and proxy rejection. The receiver is a separate class and never shares code paths with it.
- No plaintext pass is written to flash. Wallet links still go through the existing confirmation dialogs.

**Known future conflict:** moving to `targetSdk 37` makes `ACCESS_LOCAL_NETWORK` mandatory for incoming LAN connections. At `targetSdk 36` Android grants it implicitly through `INTERNET` ([docs](https://developer.android.com/privacy-and-security/local-network-permission)). This feature must not bump the target. Whoever does so later has to decide between the permission and the feature.

## 3. Transport: what was tested

Transport was the biggest unknown, so it was probed before writing this plan. Throwaway extensions sent a 3 MB binary `POST` to a plain HTTP server on the machine's private IPv4 address, from both the background context and an extension page.

| Setup | Chromium 158 | Firefox 162 |
|---|---|---|
| No host permission, server answers CORS for the extension origin | Works | Works |
| Host permission without port (`http://<ip>/*`) | Works | Works |
| Host permission with port (`http://<ip>:<port>/*`) | Works | **Fails** ([bug 1362809](https://bugzilla.mozilla.org/show_bug.cgi?id=1362809)) |
| No host permission, no CORS headers | Fails | Not tested |
| Host permission, default Firefox MV3 content security policy | n/a | **Fails**, never reaches the server |
| Control: ordinary HTTPS page to the same address | Blocked | Not tested |

Decisions from this:

- **Use plain HTTP with application-layer encryption.** A self-signed certificate would be rejected by the browser, and Android has no public API to create one.
- **The phone answers CORS, so the extension requests no LAN permission.** No `http://*/*` warning at install and no new prompt when the phone's address changes.
- **Set the extension CSP explicitly** to `script-src 'self'; object-src 'self'`. Firefox's default adds `upgrade-insecure-requests`, which rewrites our requests to HTTPS.

The draft handshake in section 4 was also run between the JDK and Web Crypto (in Node). Both sides derived the same session keys, and the phone side decrypted a message. That run used an older pairing step, since replaced by section 4.3. The session part is unchanged.

Still unproven:

- Everything on a real phone: inbound connections, always-on VPN with lockdown, hotspot mode, and the GrapheneOS network toggle.
- Client isolation on guest Wi-Fi will block the feature. We can only detect the timeout and explain it.
- Browser permission behaviour may change. The no-permission result comes from testing, not from a documented guarantee for extensions. Fallback: request `http://<ip>/*` (without port) as an optional host permission.

## 4. Protocol `PCC1`

This is a small custom protocol, so it needs careful review. It copies one known structure for everything: a pre-shared key plus ephemeral ECDH, as in TLS 1.3 `psk_dhe_ke`.

### 4.1 Primitives

| Purpose | Android | Browser |
|---|---|---|
| Key agreement | `KeyAgreement("ECDH")`, `secp256r1` | `ECDH`, `P-256` |
| Hash and MAC | `SHA-256`, `HmacSHA256` | same via `crypto.subtle` |
| Key derivation | HKDF-SHA-256 over `Mac`, about 25 lines | `HKDF` |
| Encryption | `AES/GCM/NoPadding`, 256-bit | `AES-GCM` |
| Randomness | `SecureRandom` | `crypto.getRandomValues` |

**Change from the earlier discussion: no ECDSA identity keys.** Each pairing yields one shared secret (PSK) instead. This removes signature code and the DER/raw conversion. The cost: whoever steals the PSK from one side can impersonate either side of that one pairing, so a theft means unpairing on **both** devices. That is acceptable for a one-to-one link where both devices belong to the same user.

"New key pair per connection" holds: pairing and every transfer each generate fresh ephemeral keys on both sides. Recorded traffic stays unreadable if the PSK leaks later.

### 4.2 Encoding rules

- Bodies are `application/octet-stream` with fixed field order. Variable fields carry a length prefix.
- Public keys are 65-byte uncompressed points. The phone checks length, the `0x04` prefix, coordinate range and the curve equation before use.
- `T(label, m1, m2, …)` is SHA-256 over the label and all messages, each prefixed with a 4-byte length.
- Every hash, MAC and HKDF label starts with `PCC1`.
- MACs are compared in constant time (`MessageDigest.isEqual`, `subtle.verify`).
- Fixed for the specification: integers are unsigned big-endian, nonces are 32 bytes, `sid` is 16 bytes, and names are at most 64 bytes of valid UTF-8.
- Tag and salt inputs contain only fixed-length fields, so plain concatenation is unambiguous there.
- The browser derives keys with `deriveBits` (ECDH), then `importKey("HKDF")`, then `deriveKey`. The PSK is imported as a non-extractable HMAC key with an explicit length of 256 bits, because the Web Crypto default is 512.

Phase 2 starts by freezing a byte-level specification with every label and a set of test vectors.

### 4.3 Pairing

Pairing is **one normal session (section 4.4) that uses the typed code as its key**. There is no separate handshake.

1. The user taps **Pair a browser**. The phone shows its address and a random 80-bit code as 16 characters, for example `K7QF-2M9X-4RTB-H8WC`. The alphabet leaves out characters that look alike.
2. The user types both into the extension.
3. Both sides compute `bootKey = HKDF(code, "PCC1 pairing code")` and run a session with it. The message has `kind: "pair"` and carries the browser name. The reply carries the phone name. Both are encrypted.
4. Both sides compute the lasting secret from the same session: `psk = HKDF(ECDH, salt, "PCC1 psk")`.
5. The phone saves the pairing, then replies. The browser saves it only after decrypting that reply.

Rules:

- A code works once, for at most 5 minutes, and only while the pairing screen is open.
- A session based on the code accepts only `pair`. A session based on a saved PSK never accepts `pair`.
- If the reply is lost, the phone lists a pairing the browser does not have. That is harmless. The user removes it and pairs again with a new code.
- The browser's name can be edited while pairing, because two laptops would otherwise both be called "Firefox". The phone's name comes from its system settings, and the extension can rename it. At 8 paired browsers the phone asks the user to remove one first.

**Why not compare six digits?**

| | Compare six digits | Type a 16-character code |
|---|---|---|
| Attacker's chance | 1 in 1,000,000 per attempt | 1 in 2^80, no useful guessing |
| Depends on the user | Yes, tapping "match" without looking defeats it | No, a wrong code simply fails |
| Extra protocol | Commitment, reveal, finish, long polling, attempt limits, activation | None |
| Weak point | Careless confirmation | Someone who sees the screen within 5 minutes and is on the same network |
| Effort | Compare 6 digits | Type 16 characters, once per browser |

The code must stay long. An observer can record the first message and test guesses offline, which would break a short code within the 5 minutes. A short code would need a PAKE protocol, which neither platform provides. Cracking the code after pairing gives a passive observer nothing, because the PSK also depends on the ephemeral keys.

### 4.4 Transfer

One session carries exactly one transfer.

```text
Browser                                             Phone
  POST /pcc1/hello   eb.pub, nb, tag              →  tag = HMAC(psk, "PCC1 hello" | eb.pub | nb)
                                                    finds the key that verifies the tag
                   ← sid, ep.pub, np, confirm
        both: th   = T("PCC1 session", hello, sid | ep.pub | np)
              salt = HMAC(psk, "PCC1 mix" | th)
              keys = HKDF(ECDH, salt, label)  →  confirm key, k_b2p, k_p2b
        browser verifies confirm = HMAC(confirm key, th) before sending anything private
  POST /pcc1/transfer   sid, AES-GCM(k_b2p, payload)  →
                   ← AES-GCM(k_p2b, result)
```

- The hello carries no pairing ID. The phone tries each stored PSK (at most 8 HMACs), plus the code while pairing is open. This does **not** make the browser anonymous on the network, see section 4.5.
- The GCM nonce is all zeros. This is safe only because each key encrypts exactly one message. The phone claims `sid` atomically **before reading the body** and never accepts it twice. A retry starts with a new hello.
- `th` is the additional authenticated data in both directions.
- The PSK enters through HMAC because a non-extractable Web Crypto key cannot be used directly as an HKDF salt.
- The phone remembers recent hello tags while the receiver runs and rejects replays. A hello replayed after a restart does create a session, but the attacker cannot use it. Sessions expire after 60 seconds, and at most 4 exist at once.

**Payload:** a length-prefixed JSON header, then the raw bytes.

```json
{"v": 1, "transferId": "<16 random bytes, hex>", "kind": "archive", "filename": "ticket.pkpass"}
```

`kind` is `archive` (up to 16 MiB, the existing local limit), `text` (up to 512 KiB, UTF-8) or `pair` (section 4.3). The phone strips path separators, control characters and bidirectional overrides from `filename` and cuts it to 255 characters. The download URL is **not** sent with an archive, because it may contain session tokens. As a result, **Re-fetch URL** is unavailable for these passes. Apple web service updates still work because their data is inside the pass.

**Result:** `received`, `busy`, `too_large` or `unsupported`. `received` means the phone decrypted the pass and is asking the user. It is sent right away and does not wait for the answer, so the browser says "Sent. Confirm on your phone." and does not learn whether the user imported or declined. `busy` means another pass is waiting for an answer.

**Retries:** the phone remembers received transfer IDs per pairing for 15 minutes, across receiver restarts but not app restarts. An automatic retry after a lost response keeps its ID, so the user is not asked twice. **Send again**, clicked by the user, creates a new ID. Otherwise a pass that was declined or failed to import could never be sent again.

Plain HTTP errors are unauthenticated. The extension treats them as hints and never as proof of success.

### 4.5 Threats

| Threat | Handling |
|---|---|
| Passive listener on the network | Does not see content or filename. **Does see** addresses, timing, size, and the `Origin` header. In Firefox that header holds a permanent ID unique to the installation, so transfers can be linked to one browser |
| Active attacker during pairing | Cannot take part without the code. Someone who sees the code in time **and** is on the network can pair in the browser's place, or sit between both devices unnoticed. Mitigation: one use, 5 minutes, `FLAG_SECURE`, and a hint not to show the code to others |
| Active attacker after pairing | Cannot produce a valid hello or confirm without the PSK |
| Website calling the phone | Phone accepts only `chrome-extension://` and `moz-extension://` origins and an IPv4 address as `Host`, which also stops DNS rebinding. Other installed extensions pass this check, but still fail at the code or the tag |
| Another program in the network | Can forge those headers, but fails at the tag. Can occupy or flood the receiver: we limit this but cannot prevent it |
| Malicious file from a paired browser | Parsed for the confirmation screen before the user agrees, by the same bounded parsers as any shared file. Nothing is saved, fetched or forwarded before **Import** |
| Stolen browser profile | Attacker can offer passes to the phone, which the user can decline, and impersonate the phone to the browser. Unpair on both devices. A non-extractable key stops scripts from exporting it, not from using it, and not theft of the profile |
| Traffic recorded now, broken by a future quantum computer | Not covered in v1. Document it |

### 4.6 Later suites

The version is part of the path and every label. A hybrid P-256 + ML-KEM-768 suite would become `PCC2`. Each pairing stores its suite, and neither side falls back to an older one for that pairing.

## 5. Android design

### 5.1 New classes

| Class | Android-free | Job |
|---|:---:|---|
| `CompanionCrypto` | ✅ | HKDF, point validation, transcript, key schedule |
| `CompanionProtocol` | ✅ | Session state machine, message encoding, replay and retry memory |
| `CompanionHttpServer` | ✅ | Minimal HTTP/1.1 on `ServerSocket`, limits, CORS, origin and host checks |
| `CompanionPairings` | ✅ | Stored pairings, encrypted through the existing `StoreCipher` |
| `CompanionPreview` | ✅ | Title, issuer and type for the confirmation screen, nothing else |
| `CompanionNetworks` | ✅ | Finds and ranks local addresses |
| `CompanionReceiver` | ✅ | App-scoped lifecycle, address selection, timeouts, the waiting pass |
| `CompanionSheet` | ❌ | Receive, pairing and confirmation UI, following `SetupSheet` and `ForwardingSheet` |

The Android-free classes must be added to the `javac` list in `test.sh`.

### 5.2 Receiver lifecycle

- A **sheet inside `MainActivity`**, not a new activity. `MainActivity` stays resumed, so its import listener stays attached and results, confirmations and Tutu launches work exactly as they do today.
- The server runs only while the sheet is visible. It stops when the user dismisses the sheet, after 5 minutes, or in `onStop` **unless `isChangingConfigurations()`**.
- `CompanionReceiver` lives in `PassCatcherApp`, so a rotation keeps the session. `onDestroy` has to dismiss the dialog, and that must not count as a user dismissal (same pattern as `dismissingDialogForStop`). The new activity shows the sheet again if the receiver is still running.
- **Receiving a pass:** stop listening at once, let the open response finish (up to 2 seconds, even after `onStop`), and switch the sheet to the confirmation screen. The import starts only after the tap, so it cannot cut off the response.
- **Waiting pass:** held in memory by `CompanionReceiver`, so it survives rotation and a short app switch. It is dropped on **Decline**, when the sheet is dismissed, or after 5 minutes. Only one pass waits at a time.
- After **Import** the sheet closes first, so it does not overlap `ForwardingSheet` or a confirmation dialog.
- The screen stays on while the phone listens. The sheet follows the screen privacy setting.
- Entry points: an overflow menu item and a launcher shortcut. The shortcut skips the first-launch `SetupSheet`, works in `onCreate` and `onNewIntent`, and is cleared from the intent so rotation does not reopen the sheet.
- Paired browsers are listed in the sheet with **Remove**.

### 5.3 Confirmation screen

Shows exactly this, and nothing else about the pass:

| Shown | Source |
|---|---|
| Sender | Name of the paired browser |
| Title | See below. Otherwise only the pass type, such as "Event ticket" |
| Issuer | `pass.organization`, labelled as stated by the pass, because signatures are not verified |
| Number of passes | For bundles |

- **`pass.title` must not be used directly.** The parsers fall back to the barcode text, a confirmation code, an order number or the first primary field when a pass has no proper name. `CompanionPreview` uses only the description, logo text, event, card or program name. The parsers mark which source they used, in a field that is not saved.
- No barcode, fields, seat, names, dates, images or serial numbers.
- Google Save JWTs are decoded locally, so title and issuer are available. For links that must be fetched first, the screen shows only the redacted address. Fetching starts after **Import**, and the existing dialogs for unknown hosts and redirects still follow.
- Text is cut to a safe length and stripped of control and bidirectional characters. A file that cannot be parsed shows an error without an **Import** button.
- **Decline** has default focus. `FLAG_SECURE` follows the existing setting.

### 5.4 Network rules

- Addresses come from `NetworkInterface`. `ConnectivityManager` would need `ACCESS_NETWORK_STATE`.
- Bind to one private IPv4 address, never `0.0.0.0`. `NetworkInterface` cannot tell mobile from Wi-Fi, and carriers also use `10.x` addresses. So prefer known LAN and hotspot names (`wlan`, `swlan`, `ap`, `softap`, `eth`, `rndis`, `usb`) and never use loopback, other point-to-point or mobile (`rmnet`, `ccmni`, `wwan`, `clat`) interfaces. A VPN (`tun`, `tap`, `wg`) comes last, there also with `100.64.0.0/10`. The best one is used at once. If several remain, the sheet lists all of them. It checks every 2 seconds whether the address still exists.
- Preferred port 47837 with `setReuseAddress(true)`, so the saved address also works right after a previous transfer. If it is taken, use a free port and show it.
- Accept only peers from `10/8`, `172.16/12` and `192.168/16`. Accept `127.0.0.1` only when bound to loopback, for tests and phase 5.
- `network_security_config.xml` stays as it is. It governs outgoing cleartext, not a server socket.

### 5.5 HTTP limits

Only `POST` and `OPTIONS` on the fixed paths. Headers up to 8 KiB, `Content-Length` required, no `Transfer-Encoding`, `Connection: close`. Small bodies up to 512 bytes. A transfer body is read only after claiming a live `sid`, and **only one at a time**. Others get `503`. Four parallel 16 MiB uploads could otherwise exhaust the heap. The declared length is checked before the buffer is allocated, and only a paired browser gets that far. At most 8 open connections, 4 per device, a 10-second idle timeout, 10 seconds for a small request and 120 seconds for a transfer.

### 5.6 Import bridge

- `ImportRequest` gets a `MEMORY_ARCHIVE` type that calls `importLocalArchive(bytes, filename, null, now, mode)`. Text uses the existing `TEXT` type, so host confirmation and `PassFetcher` checks still apply.
- **New `enqueueIfIdle`.** The queue deliberately holds stream descriptors and never whole archives. Sixteen queued 16 MiB archives would exhaust the heap. A companion import therefore starts only when nothing is running, queued, awaiting confirmation or awaiting Tutu handoff, checked under `importLock`. Otherwise **Import** says that another import is running and the pass keeps waiting.
- **Old errors:** opening the receive sheet dismisses an old error banner.
- **No phone-side retry for archives.** The bytes are dropped after a failure, because the browser tab still has them.
- The new factory `fromCompanion` sets `externalIntent = false` and no manual text. The existing `fromText` sets `externalIntent = true`, which closes `MainActivity` after a pass-through handoff. `fromManualText` can clear the input field.

### 5.7 Storage

One encrypted file in app-private storage: name, PSK, suite and creation date for each pairing. It uses `AndroidKeystoreCipher` with a separate key alias. It is written only on pair and unpair, off the main thread, with sync and atomic rename. If it cannot be decrypted, the sheet offers **Try again** and **Reset pairings**. It never resets by itself, because Keystore errors can be temporary. Backups are already disabled.

## 6. Extension design

Plain ES modules in `extension/`: no framework, bundler, polyfill or npm runtime package.

```text
extension/
├── manifest.base.json, manifest.chromium.json, manifest.firefox.json
├── background.js          notices passes, opens the viewer; Firefox: takes passes before they are downloaded
├── viewer.html/.js/.css   the only page: setup, the pass, settings
├── lib/source.js          gets the file from disk, the site or the page that made it
├── lib/summary.js         reads title, issuer, date, colour and logo for the viewer
├── lib/transfer.js        sends and waits; no browser-extension APIs
├── lib/protocol.js        PCC1 client, no browser-extension APIs
├── lib/phones.js          the list of phones, connecting and sending: all that needs a key
├── lib/bridge.js          Firefox: lets the viewer use phones.js in the background
├── lib/pairings.js        IndexedDB, non-extractable PSK
├── lib/detect.js          content type and URL ending
├── _locales/en, _locales/de
└── tests/                 node --test
```

### 6.1 Permissions

| Permission | When | Why |
|---|---|---|
| `downloads` | Install | Notice pass downloads |
| `contextMenus` | Install | **Send link to PassCatcher** |
| `storage` | Install | Which downloads were already seen, in memory |
| `scripting` | Install | Read a file that a page has made itself (`blob:`). Does nothing without access to that site |
| `webRequest`, `webRequestBlocking`, `webRequestFilterResponse` | Install, Firefox only | Take a pass before it becomes a download. Does nothing without access to that site |
| `file:///*` | Install, Chromium only. Has no effect until the user turns on **Allow access to file URLs** | Read a downloaded pass from disk |
| `https://<issuer>/*`, `http://<issuer>/*` | Asked per site, or once for all sites, when the user clicks **Allow** | Open passes of that site |

The manifest lists `"optional_host_permissions": ["https://*/*", "http://*/*"]`. It grants nothing at install, but the stores will ask for a justification. There is no permanent content script. The only code that ever runs in a page reads one `blob:` file, on a site the user has allowed.

`file:///*` must be a required permission in Chromium, because it does not work as an optional one. Chromium's install warning stays the same: only "Manage your downloads". The viewer opens only the path of the pass that was downloaded. Switching the access restarts the extension and closes the viewer, so the background opens it again.

`permissions.request` needs a direct user click and is the first thing its handler does. It is only called from a tab. In a popup the question went unnoticed, and Chromium closes the popup for it.

Chromium uses `background.service_worker`, Firefox `background.scripts`. Minimum versions: Chromium 123, Firefox 140.

### 6.2 Catch rules

A download is a pass if **either** matches:

| Rule | Values |
|---|---|
| Content type | `application/vnd.apple.pkpass`, `application/vnd.apple.pkpasses`, `application/x-pkpass`, `application/vnd.apple.order`, `application/vnd.apple.finance.order`, `application/vnd.espass-espass+zip` |
| Ending of the URL path or filename, ignoring case and query | `.pkpass`, `.pkpasses`, `.order`, `.espass` |

Generic types such as `application/zip` never match by themselves. The filename is often missing when a download starts, so the watcher checks again when it changes.

What happens next:

1. **Pass on a website:** the viewer opens with it, in one of the ways below. There is always a file in the downloads folder as well.
2. **Right-click on a link:** same if the URL ending matches. Any other link is sent as text, and the phone decides what to do with it, exactly as for a shared link. The extension needs no provider list.
3. **Toolbar button:** opens the viewer, to choose a file or change the settings.

How the extension gets a pass:

| Pass | Chromium with access to file URLs | Chromium without it | Firefox on an allowed site |
|---|---|---|---|
| Ordinary link, redirect | From disk | Asks for the site, fetches the URL once with cookies | Directly, in the same tab |
| Single-use link, `POST` | From disk | The user picks the file | Directly, in the same tab |
| `data:` | From disk | From the URL | From the URL |
| `blob:` that still exists | From disk | Asks for the site, reads it in the open page | Reads it in the open page |
| Deleted `blob:` | From disk | The user picks the file | The user picks the file |

**Firefox opens passes like PDFs.** `webRequest.filterResponseData` fails for responses that become downloads. So the extension changes the content type of a pass to `text/html` and removes `Content-Disposition`. The browser then keeps the response, the extension takes its bytes and shows the viewer in place of the empty page. **Back** leads to the website. The extension saves the file itself. A page instead of a pass, for example to sign in, is left alone. On a site that is not allowed yet, the pass is an ordinary download first. After **Allow** the extension fetches it again, and if that fails, the next click on the website opens it directly.

**Chromium has no such API.** A redirect rule loses the content. Extensions can only register as file handlers on ChromeOS. Reading the finished download needs one switch, which the setup points to.

Every file must start with a ZIP signature, which catches login pages. The extension never repeats a fetch automatically, because some links work once. The website page `/test-interactions/` has every case with the expected result.

### 6.3 Viewer

**One page, one pass, one main button.** The first design was a popup with a list of passes. It was hard to follow, closed at every click elsewhere, and the browser's questions went unnoticed. A new pass now takes the place of the one before, which stays in the downloads folder. There is one viewer: a second one closes the first.

- Sending has one picture from computer to phone and one short text: waiting, sending, sent or not sent. The address of the phone is behind **Not connecting?**, and its port only shows if it is unusual.
- The page shows what is needed now: connect the phone, allow the site, send, wait, done. Buttons say what they do, for example **Send to Pixel 9**.
- It shows title, issuer, date, colour and logo of the pass, up to four short fields, and the rest under **Details**. The file comes from anywhere, so sizes, entries and image dimensions are limited, texts never become HTML, links are not clickable and colours are parsed.
- The code is drawn after a click and goes away when the tab is hidden, because a pass opens by itself, perhaps on a shared screen. Before that, the page has a random blurred code, as a blurred real one could be worked out. Fields that contain the code's text are only under **Details**. `codes.js` is a port of the app's encoders, and a test compares both module by module.
- The page fetches, waits and sends. Closing the tab ends that and forgets the pass. While waiting it tries the saved address every 2 seconds. Browsers slow this down in hidden tabs, so it also tries when the tab is seen again.
- The background keeps the current pass in `storage.session` (memory only) while the viewer is open, so that reloading the page works even after the browser has stopped the background. The numbers of downloads already seen are there too. `storage.local` only ever holds that the user went to switch the access to files.

**Firefox: everything with keys and the phone happens in the background page.** Firefox's Local Network Access does not let a tab that came from a public website reach a local address, not even once it shows an extension page. The background page never was anywhere else. Besides, a private window has no access to IndexedDB, and Firefox cannot pass a `CryptoKey` between pages. So the viewer calls `lib/phones.js` in the background through `lib/bridge.js`. Private windows have a viewer of their own, so a private pass does not show up in a normal window. The browser tests declare the fake issuer public, because on one computer the difference would not show.

If the phone answers but does not recognise the browser, the viewer suggests connecting again and keeps the stored key, because that answer is unauthenticated. Connecting the same phone again replaces it.

If the phone's address has changed, the user edits it in place. The PSK identifies the phone, so no new pairing is needed.

### 6.4 Build

- `scripts/build_extension.py` merges manifests and writes two ZIPs to `dist/extension/`, with sorted paths, fixed modes and the timestamp from `build.sh`. The reproducibility check covers them.
- The extension uses the app's version. The protocol version is independent.

## 7. Tests

| Level | What | Where |
|---|---|---|
| Java unit | HKDF RFC 5869 vectors, invalid curve points, every state transition, replay, expiry, wrong PSK, truncated and oversized bodies, header limits, foreign origin and host | `PassCatcherTest`, `test.sh` |
| JS unit | Same fixed vectors, catch rules, transfers and background | `node --test` |
| **Interop** | The real `protocol.js` against the real `CompanionHttpServer` on loopback: pair, send, retry, reject | `test-companion.sh` |
| Man in the middle | A test proxy that swaps keys, alters bytes, replays messages or uses a wrong code must fail. A used or expired code must fail | Same script |
| Confirmation screen | Passes whose only name is a barcode text, confirmation code, order number or primary field show just the type. Nothing is saved or fetched before **Import** | `PassCatcherTest`, `PassCatcherTestRunner` |
| Lost messages | Drop each response in turn. Neither side may be left with a pairing that blocks sending, and nothing is imported twice | Same script |
| Fake issuer | Local site with login cookie, `SameSite=Strict`, redirect to another host, single-use link and an HTML login page | `test-companion-browser.sh` |
| Browser | The built extension in headless Chromium and Firefox: pair, open a pass in every way, send, wait, stop, two phones, permission prompt | `test-companion-browser.sh` |
| Instrumentation | Pairing storage with an isolated key alias, sheet lifecycle, rotation, `enqueueIfIdle`, import and Tutu paths, import, decline and timeout of a waiting pass | `PassCatcherTestRunner` |
| **App end to end** | `protocol.js` against the installed app, driven through its real UI: pair, send, rotate, import, decline, background, restart, remove | `test-companion.sh --emulator` |
| **Complete path** | A real browser catches a download and sends it to the installed app, which confirms and imports it | `test-companion-browser.sh --emulator` |
| Physical phone | Wi-Fi, hotspot, VPN lockdown, screen off, network toggle, GrapheneOS | Manual checklist |

**Emulator first.** Almost everything above runs on the emulator. `adb emu redir add tcp:47837:47837` forwards a port on the computer to the emulator's network address. This was checked on the API 36 image: 16 MiB arrived intact on `eth0` (`10.0.2.15`). `wlan0` was not reachable this way, so tests bind to `eth0`. The browser then connects to `127.0.0.1`. The server accepts any IPv4 address as `Host`, which still blocks DNS rebinding, so no test switch is needed.

The emulator cannot show how real Wi-Fi, a hotspot, an always-on VPN or GrapheneOS behave. That short checklist needs a physical phone once, before release.

`test-companion.sh` needs Node, so it stays separate from `test.sh` and becomes its own CI job.

## 8. Phases

Each phase ends in something testable. Phase 1 can stop the project cheaply.

| Phase | Work | Done when |
|---|---|---|
| **1. Spike** | Throwaway receiver in the dev build on the emulator, plus the probe extension | A 16 MiB transfer works from Chromium and Firefox into the app, twice in a row on the same port |
| **2. Protocol** | `CompanionCrypto`, `CompanionProtocol`, `CompanionHttpServer`, `lib/protocol.js`, vectors | Interop and man-in-the-middle tests pass, and the protocol, including the new pairing, has had a separate security review |
| **3. Phone feature** | Pairings, receiver, sheet, confirmation screen, import bridge, strings | Instrumentation passes. A scripted client can pair and import on a phone |
| **4. Desktop extension** | Pairing, viewer, detection, both packages | Full flow passes against the fake issuer in Chromium and Firefox. Manual check on three real issuer sites, one behind a login |
| **5. Phone extension** | Firefox for Android, see below | Separate go or no-go |
| **6. Release** | Documentation, website FAQ, store listings, release scripts | Release gate passes. **The physical phone checklist in section 7 is done** |

**If phase 1 or the later phone check fails:** fall back to sending wallet links by QR code and files through any existing sharing app. PassCatcher already accepts both.

### Phase 5: the extension on the phone

- **An extension cannot check the signature of the app behind `passcatcher://`.** Any app may claim that scheme.
- So the link carries no data. `passcatcher://receive` only opens the receive sheet, and the user taps once to start it, because any website could trigger the link.
- The extension then sends over `127.0.0.1` with the same protocol. A fake app does not know the PSK and gets nothing. This does require pairing once on the same phone.
- Open question for a spike: does Firefox keep the tab alive long enough once PassCatcher is in front?
- Firefox for Android has no `downloads` or context menu API, so the desktop catch rules do not work there. It would need another trigger.
- Value check first: wallet links and downloaded files already open in PassCatcher without an extension. The only gain is passes that need page context.

## 9. Documentation to update with the code

- `README.md` and `CAPABILITIES.md` say "no cleartext HTTP". This becomes: no outgoing cleartext HTTP. The optional receiver uses HTTP framing with encrypted content.
- `CAPABILITIES.md`: a companion section covering the threats and limits from section 4.5.
- `AGENTS.md`: new classes, commands, the `targetSdk 37` conflict, and the rule that the receiver never runs without a visible sheet.

## 10. Decisions

| # | Question | Decision |
|---|---|---|
| 1 | How to confirm pairing? | The more secure option, then the simpler one. The typed code wins on both (section 4.3) |
| 2 | Confirm each transfer on the phone? | Yes, showing only title, issuer and sender (section 5.3) |
| 3 | Separate app version for the companion? | No, one app. The receiver stays off until the user opens it |
| 4 | Firefox data disclosure in the manifest | Declared as personally identifying information and website content, because Mozilla counts everything that leaves the browser, also to the user's own phone |
| 5 | Store publishing | `scripts/publish.sh` submits to both stores after the app is public. Texts, reviewer notes and setup are in `store/` |

## 11. Review record

### The plan

Reviewed by Gemini 4 Neon (`high`) on 2026-12-30. Verdict: ready after listed fixes, no redesign needed. All four blockers and eight major findings were checked and are addressed above, with these differences:

| Suggestion | Decision |
|---|---|
| Cut the download watcher from v1 | **Kept, and now the main trigger.** Catching a downloaded pass is a core requirement |
| Fetch inside the page to use the right login | **Dropped after the review**, together with page scanning, to keep v1 simple. Picking the file covers those cases |
| Limit and activate pairing attempts for the six-digit comparison | **No longer needed.** The typed code replaced that design after the review, and with it the guessing attack and the half-finished pairing |
| Clear an old import error when a transfer arrives | **Clear it when the receive sheet opens**, so an error never disappears without a user action |
| Remember transfer IDs to prevent duplicates | **Adopted, plus a new ID for "Send again".** Otherwise a failed or declined import could not be repeated |

### The implementation

Also reviewed by Gemini 4 Neon (`high`), round after round until nothing substantial was left. No round found a way to read, forge or replay a pass, or to import one without consent under normal use. The real findings were about Android life cycles:

| Round | Main findings, all fixed |
|---|---|
| 1 | Endless polling with a closed sheet, a leaked activity, a waiting transfer that moved to a newly paired phone, dialogs on top of each other |
| 2 | Timers that stand still while the phone sleeps, a waiting pass lost or shown at the wrong time after a rotation |
| 3 | Two windows of the app: one could stop the receiver of the other or import a pass other than the one on screen |
| 4 | Two windows again: one that closed took the waiting pass with it, and in split screen one could stop listening under the other's sheet. Testing this showed that the sheet and questions could also appear in the wrong window |
| 5, 6 | The first fix for questions in the wrong window was too broad and has been replaced |
| 7 (popup) | Choosing another phone during a download lost the pass, a new download could take the place of the pass in the file tab, a corrected address was not used at once, and the notice about a lost pass could get lost itself |
| 8 (popup) | Commands that arrived together with a changed address did not wait for it, and **Retry** kept the old transfer number for a different phone |

Not adopted: a separate parser that reads only the title and issuer (a second parser is a second risk), and a token for the launcher shortcut (it only opens the sheet), and a hard limit when ten passes are already on their way (it would silently drop one that the user has sent).

Tried by hand on a physical phone: GrapheneOS, a NetBird VPN and a hotspot. Not yet verified by anyone: sleep on a physical phone, and local network prompts on Windows and macOS.
