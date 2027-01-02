# PCC1: the companion wire protocol

Byte-level reference for the link between the browser extension and the phone. The reasons behind it are in [`PLAN.md`](../PLAN.md), section 4. Implementations: `CompanionCrypto`, `CompanionProtocol` and `CompanionHttpServer` (Java), `extension/lib/protocol.js` (JavaScript). Test vectors: `src/test/resources/companion/vectors.json`.

## Notation

- Integers are unsigned big-endian. `u32(n)` is four bytes. `|` is concatenation. Quoted labels are ASCII without a terminator.
- `LP(x) = u32(length of x) | x`
- `HMAC` is HMAC-SHA-256. `HKDF(ikm, salt, info)` is RFC 5869 with SHA-256 and 32 bytes of output.
- `ECDH` is the 32-byte x coordinate on P-256. Public keys are 65-byte uncompressed points (`0x04 | x | y`). A receiver rejects points with another length or prefix, coordinates outside the field, and points not on the curve.
- `GCM(key, aad, data)` is AES-256-GCM with a 12-byte zero nonce and the 16-byte tag appended. Every key encrypts exactly one message.

## Keys that authenticate a session

| Key `K` | Where it comes from | Allows |
|---|---|---|
| Boot key | `HKDF(code, 32 zero bytes, "PCC1 pairing code")` | Only `kind: "pair"` |
| Pairing key | Output of pairing, see below | Everything except `pair` |

`code` is 16 characters from `0123456789ABCDEFGHJKMNPQRSTVWXYZ`, encoded as ASCII. Before use, both sides convert to upper case, drop spaces and hyphens, and read `O` as `0` and `I` or `L` as `1`.

## Requests

All requests are `POST` with `Content-Type: application/octet-stream`.

### `/pcc1/hello`

```text
request   (129)   eb(65) | nb(32) | tag(32)          tag = HMAC(K, "PCC1 hello" | eb | nb)
response  (145)   sid(16) | ep(65) | np(32) | confirm(32)
```

`eb` and `ep` are fresh public keys, `nb` and `np` fresh random bytes. Both sides compute:

```text
th      = SHA-256( LP("PCC1 session") | LP(request) | LP(sid | ep | np) )
salt    = HMAC(K, "PCC1 mix" | th)
z       = ECDH
confirm = HMAC( HKDF(z, salt, "PCC1 confirm"), th )
k_b2p   = HKDF(z, salt, "PCC1 b2p")       browser to phone
k_p2b   = HKDF(z, salt, "PCC1 p2b")       phone to browser
psk     = HKDF(z, salt, "PCC1 psk")       used only when pairing
```

The browser verifies `confirm` before it sends anything else. The phone finds `K` by checking `tag` against every key it currently accepts.

### `/pcc1/transfer`

```text
request    sid(16) | GCM(k_b2p, th, payload)
response   GCM(k_p2b, th, reply)

payload    LP(header) | content        header: UTF-8 JSON, at most 4096 bytes
reply      UTF-8 JSON
```

A `sid` is valid for one request within 60 seconds. The phone removes it before reading the rest of the body.

| Header field | Value |
|---|---|
| `v` | `1` |
| `kind` | `archive`, `text` or `pair` |
| `transferId` | 32 lower-case hex digits. Same for automatic retries, new when the user sends again. Not used for `pair` |
| `filename` | Optional, `archive` only |
| `name` | `pair` only, the browser name, at most 64 bytes |

`content` is a ZIP archive of up to 16 MiB, or UTF-8 text of up to 512 KiB, or empty for `pair`.

The reply is `{"v":1,"result":"…"}`:

| `result` | Meaning |
|---|---|
| `received` | Decrypted. The phone is asking the user. Also returned for a repeated `transferId` |
| `busy` | Another pass is waiting for an answer |
| `too_large` | Content above the limit |
| `unsupported` | Unknown kind or version, not allowed with this key, or not an archive |
| `paired` | Pairing saved. The reply also has `name`, the phone name |
| `full` | The phone already has 8 paired browsers. The code stays valid. The app normally shows no code in this case |

## HTTP status codes

These are not authenticated. Only a decrypted reply proves anything.

| Status | Meaning |
|---|---|
| 200 | Binary response as above |
| 400 | Malformed message or failed decryption |
| 403 | No accepted key matches the hello, or the request does not come from an extension |
| 404, 405, 411, 413 | Unknown path, method, missing length, body too long |
| 410 | Unknown, used or expired `sid` |
| 503 | Another upload is running |

The phone answers cross-origin preflights for `chrome-extension://` and `moz-extension://` origins only. `Host` must be an IPv4 address, which excludes DNS rebinding.
