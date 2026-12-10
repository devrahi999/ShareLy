# ShareLy — Online App-to-App P2P Transfer Plan (`com.sharely.share`)

## 1. Overview & Architecture Goals
Add end-to-end encrypted **Online App-to-App P2P Transfer** to **ShareLy** (`com.sharely.share`) on a dedicated **`Online`** tab in the bottom navigation dock, keeping the existing offline Ktor Wi-Fi/Hotspot system intact.

- **No cloud file storage:** After the 6-digit OTP handshake and sender approval, files stream over a DTLS-encrypted **WebRTC `DataChannel`**. When a direct route is unavailable, TURN relays encrypted packets and uses the relay provider’s quota.
- **Bit-for-Bit Original Quality:** Raw binary bytes stream in `64 KB` chunks with zero compression, verified end-to-end using a running **SHA-256 checksum**.
- **OTP + Explicit Sender Approval Security:** Every session uses a temporary **6-digit numeric OTP** (valid for 5 minutes, single-use) plus an explicit **Sender Allow/Reject** confirmation popup before any connection or file transfer starts.

---

## 2. Tech Stack & Pre-Configured Credentials
- **Package Name:** `com.sharely.share`
- **Signaling Backend:** Firebase Realtime Database (`com.google.firebase:firebase-bom:33.7.0` + `firebase-database` and `firebase-auth`, plugin `com.google.gms.google-services:4.4.2`). Anonymous Firebase Auth scopes writes and private signaling to the two participants. `app/google-services.json` is already present in `app/`.
- **WebRTC Engine:** `io.getstream:stream-webrtc-android:1.3.10` (16 KiB ELF alignment on both 64-bit ABIs)
- **STUN Servers (Public Free):**
  - `stun:stun.l.google.com:19302`
  - `stun:stun.cloudflare.com:3478`
- **TURN Relay Fallback (For Mobile Carrier SIM NAT):**
  - Configured in root `local.properties` via `TURN_DOMAIN`, `TURN_USERNAME`, and `TURN_CREDENTIAL`, exposed cleanly via `BuildConfig` (`buildConfig = true`).
  - Uses `turn:${BuildConfig.TURN_DOMAIN}:80` and `turn:${BuildConfig.TURN_DOMAIN}:443`.

---

## 3. UI/UX Design Architecture (Strict Obsidian-Emerald System)
Maintain 100% visual consistency with ShareLy's existing **Obsidian-Emerald** zero-border studio theme:
- **Colors:** Background `#08100C`, Primary Cards `#101E17`, Elevated Pills `#14261D` / `#1B3226`, Primary Emerald `#10B981` (`#022C22` on-primary), Secondary Amber `#F59E0B`, Error Coral `#F87171`, Primary Text `#ECFDF5`, Secondary Text `#94B5A4`.
- **Borders & Motion:** `0dp` border on all cards, pills, and buttons. `1.5dp` solid `#223D2F` (focus `#10B981`) border **exclusively** on the 6-digit OTP text input field. `BouncyTap` scale feedback (`120ms` ease-out) on all interactive elements.
- **Typography:** `Syne` for display/headings, `Plus Jakarta Sans` for UI labels, `JetBrains Mono` (`tabular-nums`) for the 6-digit OTP, transfer speeds (`MB/s`), file sizes, and ETA.

### Dedicated `Online` Bottom Nav Tab Layout
1. **Floating Capsule Dock Update:** Expand the bottom capsule navigation dock cleanly to **5 tabs**: `Home`, `Send`, `Online`, `History`, `Settings` (with compact spacing so all 5 pills fit comfortably on `360dp+` screens).
2. **Top Segmented Pill Switcher inside `Online` Tab:**
   - **`Send Online`** | **`Receive Online`**
3. **`Send Online` View:**
   - **File Selection & Queue Summary Card:** Reuses `FileQueueRepository` (with quick category pickers for Photos, Videos, Documents, Archives, and Installed Apps) showing queued file count and total size.
   - **OTP Generator Hero Card:** Solid `#101E17` card with **Generate 6-Digit OTP** button (`#10B981`). Once active, displays large spaced monospace digits (e.g., `849 201`), countdown timer (`Expires in 04:58`), 1-tap **Copy Code** button, **Share Invite** button (Android share sheet), and **Cancel Room** button.
   - **Sender Approval Dialog:** Borderless `#101E17` modal popup triggered when a receiver enters the OTP: `"<Receiver Device Name> wants to connect"` with **Reject** (`#1B3226`) and **Allow & Send** (`#10B981`) buttons.
   - **Live P2P Transfer Telemetry Card:** Circular emerald progress ring (`%`), current filename, `transferred / total`, `MB/s` speed, and `SHA-256 Verified` status badge.
4. **`Receive Online` View:**
   - **Enter 6-Digit OTP Card:** Solid `#101E17` card with a bordered 6-digit numeric `EditText` (`maxLength = 6`, `inputType = number`), paste helper button, and solid `#10B981` **Connect & Receive** button.
   - **Status & Incoming Progress Card:** Displays `"Waiting for sender approval..."`, live transfer progress ring + `MB/s` speed during download, and integrates seamlessly with `SettingsManager.autoSaveIncoming` (`Downloads/ShareLy` direct save vs. `PendingIncomingRepository` manual review with automatic cache cleanup).

---

## 4. Signaling & Chunked Transfer Protocol

### Firebase Realtime Database Schema (`p2p_rooms/{otp}`)
- `senderDeviceName`: String
- `receiverDeviceName`: String?
- `roomId`, `senderId`, `receiverId`: Room generation and Firebase participant IDs for access checks
- `status`: `"WAITING"` | `"REQUESTED"` | `"APPROVED"` | `"REJECTED"` (connected rooms are immediately deleted)
- `createdAt`: Server timestamp (rooms older than 5 minutes are rejected and purged)
- `offerSdp`: String?
- `answerSdp`: String?
- `senderCandidates`: Map of ICE candidates
- `receiverCandidates`: Map of ICE candidates
- **Auto-Cleanup:** `onDisconnect().removeValue()` attached on room creation, plus explicit `removeValue()` immediately after the WebRTC `DataChannel` opens, on rejection, or on cancel.

### Binary Wire Protocol over Reliable Ordered `DataChannel`
1. `MANIFEST` (JSON text frame): `{ "type": "MANIFEST", "senderDevice": "...", "fileCount": 3, "totalBytes": 124500000 }`
2. `FILE_START` (JSON text frame): `{ "type": "FILE_START", "index": 0, "name": "...", "size": ..., "mimeType": "...", "sha256": "..." }`
3. `BINARY_CHUNKS` (Raw `ByteBuffer` binary frames): `64 KB` (`65536` bytes) per chunk. Sender pauses briefly whenever `dataChannel.bufferedAmount() > 4 * 1024 * 1024` (4 MB backpressure threshold) to prevent OOM on multi-GB files.
4. `FILE_END` (JSON text frame): `{ "type": "FILE_END", "index": 0, "sha256": "..." }` — Receiver compares its running `SHA-256` digest against the sender's hash, finalizes saving to `Downloads/ShareLy` (or `PendingIncomingRepository`), and inserts a `TransferEntity` record (`"SENT"` / `"RECEIVED"` with `"Online P2P · <DeviceName>"`) into `AppDatabase`.
5. `SESSION_COMPLETE` (JSON text frame): Signals all files transferred cleanly.

The receiver echoes `FILE_END` after accepting each verified file and `SESSION_COMPLETE` after the batch. A reverse `WINDOW_ACK` per 4 MiB of a file keeps disk writes from falling behind the network. The sender records only acknowledged files; manual-review receipt is recorded on the receiving device only after the user saves it.

---

## 5. Implementation Milestones
- **Online Phase 1 (Backend Networking Engine):**
  - Configure Gradle (`google-services`, `firebase-database`, `stream-webrtc-android`, `BuildConfig` TURN fields from `local.properties`).
  - Build `FirebaseSignalingRepository` and `WebRtcP2PManager` with `64 KB` chunked streaming, backpressure flow control, `SHA-256` verification, and unit tests.
- **Online Phase 2 (Dedicated `Online` Tab UI & Service Wiring):**
  - Add the 5th **`Online`** tab to the floating capsule bottom navigation dock.
  - Build the `Online` screen (`Send Online` / `Receive Online` switcher, 6-digit OTP generator & countdown, Receiver OTP input, Sender Allow/Reject popup, and live transfer telemetry).
   - Keep `ShareForegroundService` active from room setup through transfer cleanup. Online and LAN can run and stop independently.
   - Verify with `./gradlew assembleDebug` and `./gradlew testDebugUnitTest`; check APK ZIP alignment and both 64-bit ELF binaries. Live tests require Firebase setup and two Android devices.
