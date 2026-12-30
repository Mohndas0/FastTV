# FastLink v1 Protocol Specification

FastLink v1 is the native zero-config LAN discovery, direct link queuing, and raw streaming file transfer protocol implemented by **Fast TV** (`com.fasttv.app`). Companion senders (`FastDownloader` on Android and `FastDesktop` on Windows/Rust) must implement this exact contract.

- **Protocol Identifier:** `fastlink-v1`
- **HTTP Transport:** Embedded Ktor CIO, plain HTTP on LAN (`0.0.0.0`), plus a tiny self-contained mobile Web Setup page at `GET /setup`.
- **Default HTTP Port:** `47655` (auto-falls back to `47656..47665`, then an ephemeral port if busy).
- **Default UDP Discovery Port:** `47656`.
- **Safety Margin:** `150 MiB` (`157286400` bytes) free space required beyond the incoming file size.

---

## 1. Dual Zero-Config LAN Discovery (Wi-Fi & Ethernet)

Fast TV enumerates `NetworkInterface.getNetworkInterfaces()` and selects an active, non-loopback IPv4 address (preferring `eth*` / `wlan*` RFC1918 LAN addresses).

### 1.1 mDNS / NSD Service (`_fastlink._tcp.`)
- **Service Type:** `_fastlink._tcp.`
- **Port:** Active HTTP port (e.g. `47655`)
- **TXT Records:**
  | Key | Example | Description |
  | --- | --- | --- |
  | `v` | `1` | Protocol version |
  | `role` | `tv` | Device role |
  | `name` | `Fast TV` | User-visible device name |
  | `port` | `47655` | Active HTTP port |
  | `freeBytes` | `12884901888` | Active storage free space in bytes |
  | `totalBytes` | `32212254720` | Active storage total capacity in bytes |

### 1.2 UDP Broadcast Responder (Port `47656`)
- Sender broadcasts or unicasts a UTF-8 datagram containing the exact payload:
  ```
  FASTLINK_DISCOVER_V1
  ```
- Receiver responds directly to sender `IP:port` with a UTF-8 JSON `DeviceInfoDto` (identical schema to `GET /api/v1/info`).

---

## 2. HTTP Endpoints

All JSON responses use `Content-Type: application/json; charset=UTF-8`.
Errors return:
```json
{
  "status": "error",
  "message": "Human-readable reason"
}
```

### 2.1 `GET /`
Health / service fingerprint (and convenience redirect for browsers).

- When the request includes `Accept: text/html`, responds with `302 Found` redirecting to `/setup`.
- Otherwise returns **Response (`200 OK`):**
```json
{
  "service": "fastlink-v1",
  "app": "FastTV"
}
```

### 2.2 `GET /api/v1/info`
Returns device capabilities, network endpoint, active storage space, and live counters (`DeviceInfoDto`).

- **Response (`200 OK`):**
```json
{
  "protocol": "fastlink-v1",
  "app": "FastTV",
  "appVersion": "1.0.0-phase1",
  "deviceName": "Fast TV",
  "ip": "192.168.1.42",
  "port": 47655,
  "freeBytes": 12884901888,
  "totalBytes": 32212254720,
  "storagePath": "/storage/emulated/0/Android/data/com.fasttv.app/files/Movies/FastTV",
  "activeTransfers": 0,
  "activeDownloads": 1
}
```

### 2.3 `POST /api/v1/link`
Enqueues a direct HTTP/HTTPS or HLS (`.m3u8`) media URL into the Fast TV Download Engine.

- **Request Body (`LinkRequestDto`):**
```json
{
  "url": "https://cdn.example.com/movie.mp4",
  "fileName": "Movie.mp4",
  "headers": {
    "Referer": "https://example.com/",
    "User-Agent": "FastDownloader/1.0"
  },
  "subtitleUrl": "https://cdn.example.com/movie.srt"
}
```
  - `url` (required): Must use `http://` or `https://` scheme.
  - `fileName` (optional): Sanitized target filename.
  - `headers` (optional): Forwarded on every direct segment, playlist, AES-128 key, HLS segment, and subtitle fetch.
  - `subtitleUrl` (optional): Must use `http://` or `https://` if present. Downloaded, normalized to UTF-8 `.srt`, and paired automatically after video completion.

- **Response (`202 Accepted`):**
```json
{
  "id": "550e8400-e29b-41d4-a716-446655440000",
  "status": "queued"
}
```
- **Errors:** `400 Bad Request` for malformed JSON or unsupported URL scheme.

### 2.4 `POST /api/v1/upload/check`
Pre-flight check before streaming a large binary upload.

- **Request Body (`UploadCheckRequestDto`):**
```json
{
  "fileName": "Movie.mkv",
  "sizeBytes": 1572864000,
  "kind": "video"
}
```
  - `kind`: `"video"` | `"subtitle"` | `"other"`.

- **Response (`200 OK`, `UploadCheckResponseDto`):**
```json
{
  "accepted": true,
  "reason": null,
  "freeBytes": 12884901888,
  "requiredBytes": 1730150400
}
```
  - When `freeBytes < sizeBytes + 157286400` or `fileName` is unsafe, returns `200 OK` with `"accepted": false` and a populated `"reason"`.

### 2.5 `POST /api/v1/upload`
Raw streaming binary upload (`Content-Type: application/octet-stream`).
Receiver streams directly from the network socket in `64 KiB` chunks into a `.part` file on disk (zero OOM even for 10 GB+ files).

- **Required Headers:**
  | Header | Format | Description |
  | --- | --- | --- |
  | `X-FastLink-Filename` | URL-encoded UTF-8 | Target filename (path traversal rejected with `400`) |
  | `X-FastLink-Kind` | `video` \| `subtitle` \| `other` | Asset category |
  | `X-FastLink-Total-Bytes` | Non-negative decimal `Long` | Declared total byte size |

- **Optional Headers:**
  | Header | Format | Description |
  | --- | --- | --- |
  | `X-FastLink-Pair-Video` | URL-encoded UTF-8 | Exact filename of the video this subtitle pairs to (e.g. `savedFileName` returned by the video upload) |
  | `X-FastLink-Sha256` | 64-char hex string | Optional SHA-256 digest verified on completion (`422` on mismatch) |

- **Exact Response (`200 OK`, `UploadSuccessDto`):**
```json
{
  "status": "ok",
  "savedFileName": "Movie (1).mkv",
  "savedPath": "/storage/.../FastTV/Movie (1).mkv",
  "bytes": 1572864000,
  "pairedSubtitle": null
}
```
  - **Important for senders:** Always pass the returned `savedFileName` (not the original local name) as `X-FastLink-Pair-Video` when uploading a companion subtitle, because duplicate video filenames are auto-deduplicated (`Movie (1).mkv`).
  - For paired subtitle uploads, `pairedSubtitle` is set to the resulting filename (e.g. `"Movie (1).srt"`), and any existing matching sidecar subtitle is cleanly replaced.

- **Smart Subtitle Routing:**
  - `.zip`, `.rar` (RAR4), `.gz`: Extracted safely with path-traversal/Zip Slip protection. Only `.srt`, `.vtt`, `.ass`, and `.ssa` entries are read; junk files (`.txt`, `.nfo`, etc.) are never written to disk. The archive is **deleted immediately** inside a `finally` block. Rare RAR5 archives fail gracefully with an Arabic advisory message.
  - Encoding normalization: Pure-Kotlin heuristic detects UTF-8 BOM, UTF-16 LE/BE BOM, strict UTF-8, `Windows-1256` (`CP1256`), and `ISO-8859-6` (Arabic), outputting clean UTF-8 without BOM.
  - Format normalization: `.vtt`, `.ass`, and `.ssa` files are converted to clean `.srt` (with override tags like `{\an8}` stripped).
  - If `X-FastLink-Pair-Video` is omitted for a subtitle upload, Fast TV prompts the user on screen to pick a local video to pair with.

- **Error Codes:**
  - `400 Bad Request`: Missing/invalid header, unsafe/traversal filename (`../`), or `.zip` with no valid subtitle entry.
  - `422 Unprocessable Entity`: `X-FastLink-Sha256` checksum mismatch (`.part` deleted immediately).
  - `499 Client Closed Request`: Cancelled by user on TV (`.part` deleted immediately).
  - `507 Insufficient Storage`: Free space below `X-FastLink-Total-Bytes + 150 MiB`.

### 2.6 `GET /api/v1/status`
Returns active/recent transfers and downloads summary (`ServerStatusDto`).

- **Response (`200 OK`):**
```json
{
  "protocol": "fastlink-v1",
  "activeTransfers": 0,
  "activeDownloads": 1,
  "transfers": [],
  "downloads": []
}
```

### 2.7 `POST /api/v1/config/keys` (PIN-Protected LAN API Key Push)
Allows companion senders (`FastDownloader` / `FastDesktop`) to push API keys and tokens to Fast TV over LAN—eliminating painful TV D-Pad typing.

- **How it works:**
  1. On Fast TV, user opens **Settings → مفاتيح الترجمة والتحديث → استلام المفاتيح عبر الشبكة (PIN)**.
  2. Fast TV generates a random single-use **4-digit PIN** valid for **5 minutes** and displays `IP:Port` + `PIN` on screen.
  3. Companion sender sends `POST /api/v1/config/keys` with the active `pin` and any subset of fields to update.

- **Request Body (`ConfigKeysRequestDto`):**
```json
{
  "pin": "4821",
  "subdlApiKey": "your-subdl-key",
  "openSubtitlesApiKey": "your-os-key",
  "openSubtitlesBridgeUrl": "https://fastsub-bridge.example.workers.dev",
  "geminiApiKey": "your-gemini-key",
  "geminiModel": "gemini-2.5-flash",
  "githubToken": "ghp_optional_pat"
}
```
  - All incoming key/token fields are automatically trimmed to guard against mobile copy-paste spaces/newlines.
  - Only **non-null** fields are updated; passing `""` (empty string) explicitly clears that key/token or resets `openSubtitlesBridgeUrl` back to direct mode.
  - `openSubtitlesBridgeUrl` is normalized on save: trimmed, trailing `/` stripped, and `https://` auto-prepended if no `http://` or `https://` scheme is provided.
  - `geminiModel` defaults back to `"gemini-2.5-flash"` if set to blank.

- **Response (`200 OK`, `ConfigKeysResponseDto`):**
```json
{
  "status": "ok",
  "updatedFields": ["subdlApiKey", "openSubtitlesBridgeUrl", "geminiApiKey"]
}
```
  - The PIN is **immediately invalidated** after a successful push.

- **Errors:**
  - `400 Bad Request`: Malformed JSON.
  - `403 Forbidden`: Missing, wrong, already-used, or expired PIN.

- **Security Guarantee:**
  - API keys, tokens, bridge URLs, and PINs are **NEVER** exposed in `GET /api/v1/info`, `GET /api/v1/status`, `GET /setup`, UDP discovery responses, NSD TXT records, logs, or crash output.

### 2.8 `GET /setup` (Mobile-Friendly LAN Web Setup)
Serves a tiny, self-contained Arabic RTL Noir-themed HTML/CSS/JS configuration page with `Content-Type: text/html; charset=UTF-8` and `Cache-Control: no-store`.

- Allows the user to open `http://<TV_IP>:47655/setup` on their phone, enter the 4-digit PIN displayed on TV, and paste any subset of API keys or the optional OpenSubtitles Cloudflare Worker bridge URL.
- **Zero-Secret-Leak Guarantee:** The HTML form renders empty inputs only and NEVER pre-fills, displays, or embeds any previously saved key, token, bridge URL, or active PIN.
- **Non-Destructive Partial Updates:** Client-side JavaScript trims each value and submits **only non-empty fields** (plus `pin`) to `POST /api/v1/config/keys` so updating one field never wipes existing keys. An explicit unchecked checkbox allows clearing `openSubtitlesBridgeUrl` back to direct mode.

---

## 3. Quick `curl` Examples

```bash
# Info
curl http://192.168.1.42:47655/api/v1/info

# Queue a link with custom headers
curl -X POST http://192.168.1.42:47655/api/v1/link \
  -H "Content-Type: application/json" \
  -d '{"url":"https://example.com/video.m3u8","headers":{"Referer":"https://example.com/"}}'

# Upload a video
curl -X POST http://192.168.1.42:47655/api/v1/upload \
  -H "Content-Type: application/octet-stream" \
  -H "X-FastLink-Filename: Movie.mkv" \
  -H "X-FastLink-Kind: video" \
  -H "X-FastLink-Total-Bytes: $(stat -c%s Movie.mkv)" \
  --data-binary @Movie.mkv

# Push API keys using the active 4-digit PIN displayed on TV
curl -X POST http://192.168.1.42:47655/api/v1/config/keys \
  -H "Content-Type: application/json" \
  -d '{"pin":"4821","geminiApiKey":"AIza...","subdlApiKey":"..."}'
```
