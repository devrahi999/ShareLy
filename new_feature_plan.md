# ShareLy — Next-Gen Convenience & Discovery Plan (`come.sharely.share`)

## 1. Overview & Design Principles
Enhance **ShareLy** (`come.sharely.share`) with three high-impact, zero-cloud-cost features while strictly maintaining our **Obsidian-Emerald** zero-border studio theme (`#08100C` background, `#101E17` primary cards, `#14261D` / `#1B3226` elevated pills, `#10B981` emerald primary, `#F59E0B` amber secondary, `BouncyTap` micro-interactions, and `1.5dp` borders restricted exclusively to text inputs):

1. **Share from Any App (Android System Share Sheet Integration)**
2. **Nearby Radar Auto-Discovery & 1-Tap App-to-App Local Transfer (`NsdManager` + Local Ktor Tunnel)**
3. **Web Portal Live Thumbnails & In-Browser Video/Audio/PDF Streaming Preview (`HTTP 206 Range`)**

All three features integrate cleanly with our existing separated `localQueue` and `onlineQueue` in `FileQueueRepository`, `PendingIncomingRepository`, `SettingsManager`, and `AppDatabase`.

---

## 2. Feature 1: Android System Share Sheet Integration

### Goal
Allow users to share single or multiple files, photos, videos, documents, APKs, or web links directly into **ShareLy** from any Android app (Gallery, Google Photos, Chrome, YouTube, File Manager, Telegram) via the standard Android Share Sheet.

### Technical & UI Architecture
1. **Manifest Intent Filters (`AndroidManifest.xml`):**
   - Register `MainActivity` (with `android:launchMode="singleTask"`) to handle:
     - `android.intent.action.SEND` (`mimeType="*/*"`, including `text/plain` for links/notes)
     - `android.intent.action.SEND_MULTIPLE` (`mimeType="*/*"`)
2. **Safe URI Extraction & Permission Retention (`IncomingShareHandler.kt`):**
   - Extract `Intent.EXTRA_STREAM` (single `Uri` or `ArrayList<Uri>`) and `Intent.EXTRA_TEXT` from both `onCreate` and `onNewIntent`.
   - Immediately resolve display names, byte sizes, and MIME types via `ContentResolver` while the temporary `FLAG_GRANT_READ_URI_PERMISSION` grant is active.
3. **Smart Routing Bottom Sheet (`ExternalShareChooserSheet`):**
   - **If `text/plain` (Link or Note) is shared:** Route directly to the **Clipboard (`Send to browser`)** input and pre-fill it with a 1-tap **Send Now** action.
   - **If 1 or more files are shared:** Present a compact borderless `#101E17` chooser sheet showing the file count and total size (`"3 files · 42.5 MB"`) with two `#10B981` / `#14261D` action cards:
     - **`Share via Local Wi-Fi`** -> Appends files to `FileQueueRepository.localQueue`, switches to the `Send` tab (or auto-starts local portal), and readies them for nearby transfer.
     - **`Share via Online P2P`** -> Appends files to `FileQueueRepository.onlineQueue` and switches directly to `Online -> Send Online` so the user can generate a 6-digit OTP immediately.

---

## 3. Feature 2: Nearby Radar Auto-Discovery & 1-Tap App-to-App Local Transfer

### Goal
Eliminate QR scanning and manual IP entry when two ShareLy Android devices are on the same Wi-Fi router or Personal Hotspot. Devices automatically appear on a live **Nearby Radar** on the `Home` screen and transfer files directly **app-to-app** without opening a web browser.

### Technical & UI Architecture
1. **Zero-Permission Local Discovery (`NearbyDiscoveryManager.kt` using `NsdManager`):**
   - Register and discover devices under mDNS service type `_sharely._tcp.` whenever the app is in the foreground (`onStart` / `onStop` lifecycle-aware to preserve battery).
   - Advertise service attributes: `deviceName` (sanitized user/model label), `port` (active Ktor port, default `8080`), `deviceId` (random per-session ephemeral UUID to filter out self-discovery), and `pinRequired` (`"1"` or `"0"`).
   - Maintain a deduplicated `StateFlow<List<NearbyPeer>>` of active ShareLy devices on the local subnet.
2. **Home Screen Nearby Radar UI (`Home` Tab):**
   - Below the main connection status card on `Home`, display a sleek `#101E17` **Nearby ShareLy Devices** radar strip:
     - When scanning and none found yet: subtle pulsing emerald radar indicator with *"Searching nearby devices on same Wi-Fi..."*.
     - When peers are discovered: horizontal tappable device pills (`BouncyTap`) showing a device icon, peer name (e.g., *"Galaxy A54"*), and **`Tap to Send`** badge.
3. **App-to-App Handshake & Direct Transfer Protocol:**
   - **Step 1 (Sender Initiates):** When the sender taps a discovered peer avatar on `Home` (if `localQueue` is empty, prompt them to pick files first; if `localQueue` has files, initiate immediately):
     - Sender sends a lightweight `POST http://<peerIp>:<peerPort>/api/nearby/pair-request` JSON payload (`senderDeviceName`, `senderIp`, `senderPort`, `fileCount`, `totalBytes`, and optional PIN if required).
   - **Step 2 (Receiver In-App Approval):**
     - Receiver's ShareLy app displays a borderless `#101E17` modal popup: `"<Sender Device> wants to send X files (YY.Y MB)"` with **Decline** (`#1B3226`) and **Accept** (`#10B981`).
   - **Step 3 (Direct App-to-App Streaming — No Browser Needed):**
     - Once accepted, the receiver returns a one-time session `pairToken` (`UUID`).
     - Sender streams all files from `FileQueueRepository.localQueue` (including `.apk` / `.apks` app bundles) directly to `POST http://<peerIp>:<peerPort>/api/upload` using the `pairToken` header, displaying real-time progress (`%`, `MB/s`) on both phones.
     - Receiver saves incoming files into `Downloads/ShareLy` (or routes through `PendingIncomingRepository` if Auto-Save is disabled) and logs the transfer in `AppDatabase`.

---

## 4. Feature 3: Web Portal Live Thumbnails & In-Browser Streaming Preview

### Goal
Allow receivers viewing the Local Web Portal (`http://<ip>:8080`) on a laptop, iPhone, or tablet browser to visually inspect photos and stream videos, audio, or PDFs directly inside the browser before deciding to download large files.

### Backend Architecture (`KtorFileServer.kt`)
1. **Fast Downscaled Photo Thumbnails (`GET /api/thumbnail/{id}`):**
   - Protected by the active PIN session token when PIN lock is enabled.
   - For image MIME types (`image/*`), decode a memory-safe downscaled bitmap (`maxWidth = 240px`, `inSampleSize` calculated via `BitmapFactory.Options`) and serve compressed JPEG bytes (`quality = 80`) with `Cache-Control: private, max-age=300` so large photo galleries load almost instantaneously without OOM.
2. **HTTP Range Streaming Endpoint (`GET /api/preview/{id}`):**
   - Protected by the active PIN session token when PIN lock is enabled.
   - Serve files with `Content-Disposition: inline` and proper `Content-Type` (`video/mp4`, `audio/mpeg`, `application/pdf`, `image/*`).
   - Implement full **HTTP `Range: bytes=start-end` (`206 Partial Content` + `Accept-Ranges: bytes` + `Content-Range`)** support for seekable streaming so browsers can scrub forward/backward through multi-GB videos without buffering the entire file into RAM.

### Web Portal Frontend (`app/src/main/assets/web/`)
1. **Live Image Thumbnails in File Rows:**
   - For image items in **Shared from Phone**, render a crisp `44x44px` rounded-square `<img src="/api/thumbnail/{id}">` preview thumbnail instead of the generic `IMG` text badge (falling back gracefully to the badge if thumbnail loading fails).
2. **Inline Preview Action & Modal Viewer:**
   - Add a compact **Preview** (eye/play) pill button next to **Download** for supported media types (`image/*`, `video/*`, `audio/*`, `application/pdf`).
   - Tapping **Preview** opens a sleek Obsidian-Emerald (`#101E17`) modal overlay inside the web page:
     - **Images:** Full-resolution responsive viewer with filename and direct **Download** button.
     - **Video & Audio:** Native HTML5 `<video controls playsinline preload="metadata">` / `<audio controls>` player streaming directly from `/api/preview/{id}`.
     - **PDFs:** Embedded `<iframe>` / `<object>` document viewer.
   - Closing the modal immediately pauses media playback and clears the `src` attribute to release network sockets cleanly.

---

## 5. Implementation Phases
- **Feature Phase 1 (System Share Sheet + Web Portal Thumbnails & Streaming Preview):**
  - Implement `IncomingShareHandler` + `ExternalShareChooserSheet` for external app sharing.
  - Add `/api/thumbnail/{id}` and HTTP `206 Range` `/api/preview/{id}` routes in `KtorFileServer.kt` plus thumbnail cards and modal media/PDF previewer in `assets/web/`.
- **Feature Phase 2 (Nearby Radar Auto-Discovery & 1-Tap App-to-App Local Transfer):**
  - Implement `NearbyDiscoveryManager` (`NsdManager`), Home tab radar UI, `/api/nearby/pair-request` handshake, receiver approval modal, and direct app-to-app upload client.


---

---

# ShareLy — Phase II Expansion: Advanced Utility & Privacy Suite (`come.sharely.share`)

> **STATUS NOTE FOR AGENT:** All features listed above in this document (Android System Share Sheet integration, Nearby Radar Auto-Discovery & 1-Tap App-to-App Local Transfer, and Web Portal Live Thumbnails & HTTP Range Streaming Preview) are **already implemented and verified**. Do NOT re-implement or break any existing functionality above; build cleanly on top of the current codebase.

## 1. Overview & Strict Guardrails
Extend **ShareLy** (`come.sharely.share`) with five high-value, zero-cloud-cost features while maintaining 100% compatibility with our existing separated `localQueue` / `onlineQueue`, simultaneous dual-mode transfers, `PendingIncomingRepository`, `SettingsManager`, and `AppDatabase`:

1. **Whole Folder Transfer (Preserving Sub-Folder Structure)**
2. **Smart Auto-Sort Folders & Duplicate Shield**
3. **View-Once / Protected Share (Ephemeral Privacy Mode)**
4. **Auto-Resume for Interrupted Large Transfers (Byte-Offset Checkpointing)**
5. **Quick Voice Note Drop (1-Tap Ephemeral Audio Message)**

### Mandatory Design & Build Guardrails
- **Obsidian-Emerald Design System:** `#08100C` background, `#101E17` primary cards, `#14261D` / `#1B3226` elevated pills, `#10B981` emerald primary (`#022C22` on-primary), `#F59E0B` amber secondary, `#F87171` coral error/warning, `#ECFDF5` primary text, `#94B5A4` secondary text, `BouncyTap` scale feedback, and `1.5dp` borders restricted exclusively to text inputs.
- **Zero Technical Jargon in User Copy:** Never expose internal library or protocol names (`Firebase`, `WebRTC`, `Ktor`, `STUN`, `TURN`, `HTTP`, `MediaStore`, `SHA-256`, `packets`, etc.) in user-facing UI labels, error dialogs, `About`, or `Privacy Policy`.
- **Debug Builds Only:** At the end of each phase, verify with `./gradlew testDebugUnitTest` and `./gradlew assembleDebug`. Do NOT run any release build task.

---

## 2. Feature Specifications

### Feature A: Whole Folder Transfer (Preserving Directory Trees)
- **Goal:** Allow users to select an entire folder (e.g., photo albums, study notes, project directories) and transfer all nested files while preserving the exact sub-folder hierarchy on the receiving device.
- **Architecture:**
  1. **Model Extension (`StagedFile`):** Add `val relativePath: String? = null` (sanitized relative directory path such as `"CollegeNotes/Physics"`—stripping any `..` path traversal segments strictly).
  2. **Folder Picker (`ActivityResultContracts.OpenDocumentTree`):**
     - Add a **`Folder`** quick-picker tile/button alongside `Photos`, `Videos`, `Documents`, and `Archives` on both the `Send` tab (`localQueue`) and `Online -> Send Online` (`onlineQueue`).
     - Recursively traverse selected `DocumentFile` trees on `Dispatchers.IO`, enqueueing every file with its `relativePath` preserved and displaying folder badges/paths in queue rows.
  3. **Receiver Path Preservation:**
     - **Android App Receiver (Local & Online P2P):** When saving to `MediaStore.Downloads` (`Android 10+`), set `MediaColumns.RELATIVE_PATH` to `Environment.DIRECTORY_DOWNLOADS + "/ShareLy/" + sanitizedRelativePath` (falling back to `File(downloadsDir, "ShareLy/$sanitizedRelativePath")` on older APIs).
     - **Web Portal:** Display relative folder paths beneath filenames in **Shared from Phone**, and ensure **Download All (ZIP)** preserves the exact nested folder hierarchy inside the streamed ZIP archive.

---

### Feature B: Smart Auto-Sort Folders & Duplicate Shield
- **Goal:** Keep the user's `Downloads/ShareLy` directory organized automatically and prevent wasted storage from duplicate transfers.
- **Architecture (`SettingsManager`, `IncomingFileSaver`, `SettingsActivity`):**
  1. **Settings Toggles (in `Settings` tab under Storage & Organization):**
     - **`Auto-Sort Incoming Files` (Default: `OFF`):** When enabled, automatically route saved incoming files into category sub-folders inside `Downloads/ShareLy/`:
       - Images -> `Downloads/ShareLy/Photos/`
       - Videos -> `Downloads/ShareLy/Videos/`
       - Documents & Text -> `Downloads/ShareLy/Documents/`
       - Installed Apps / APKs -> `Downloads/ShareLy/Apps/`
       - Archives (`zip`, `rar`, `7z`, `tar`) -> `Downloads/ShareLy/Archives/`
       - *(Note: If a file comes from a Whole Folder Transfer with an explicit `relativePath`, preserve its folder structure rather than flattening it).*
     - **`Duplicate Shield` (Default: `ON`):** Before saving an incoming file to `Downloads/ShareLy` (both during Auto-Save and `Incoming Files` manual save), check whether a file with the same display name and exact byte size already exists in the target ShareLy folder.
       - When duplicates are detected, show a sleek Obsidian-Emerald prompt (`"1 duplicate file already exists on your phone"`) offering **`Skip Duplicates`**, **`Keep Both (Rename)`**, or **`Replace Existing`**.

---

### Feature C: View-Once / Protected Share (Ephemeral Privacy Mode)
- **Goal:** Let senders share sensitive photos, IDs, tickets, or PDFs in **View-Once Mode** so the recipient can inspect them once without downloading or keeping a permanent copy.
- **Architecture:**
  1. **Sender Toggle:** Add a compact **`View-Once`** lock pill toggle (`#14261D` off / `#F59E0B` amber active badge) on both the `Send` tab (for Local Portal / Nearby) and `Online -> Send Online`.
  2. **Web Portal Enforcement (`KtorFileServer.kt` & `assets/web/`):**
     - When `viewOnce` is active on a shared session or file, omit/disable the **Download** button in the web portal UI, hide direct download endpoints for that item (`403` on `/api/download/{id}`), and allow opening only inside the in-browser **Preview** modal (with right-click/drag save disabled and a `"View-Once · Download Disabled"` badge). Once the receiver closes the preview or ends the session, revoke access to that item.
  3. **Android App-to-App Enforcement (`FilePreviewActivity.kt`):**
     - When an incoming file is flagged `isViewOnce = true` (via Nearby App-to-App or Online P2P), do NOT save it to `Downloads/ShareLy`.
     - Instead, open it exclusively inside `FilePreviewActivity` with `WindowManager.LayoutParams.FLAG_SECURE` enabled (blocking screenshots and screen recording), display a `"View-Once · Deletes when closed"` banner, and immediately delete the temporary cache file in `onDestroy()` / when closed.

---

### Feature D: Auto-Resume for Interrupted Large Transfers
- **Goal:** Prevent multi-GB videos or archives from restarting at `0%` if Wi-Fi flickers, a browser refreshes, or a mobile network momentarily drops during transfer.
- **Architecture:**
  1. **Partial Transfer Staging (`cacheDir/partial_transfers/`):**
     - Store in-progress incoming files under a deterministic key (`<sanitizedFileName>_<expectedSizeBytes>.part`) along with metadata (`transferredBytes`, `sha256`, `updatedAt`), auto-cleaning incomplete `.part` files older than 24 hours.
  2. **Online P2P & Nearby App-to-App Resume Handshake:**
     - Before streaming a file's binary chunks (`WebRtcP2PManager` and `NearbyTransferClient`), send `FILE_START` with `name`, `size`, and `sha256`.
     - The receiver checks if a matching `.part` file exists with `0 < existingBytes < size` and replies with `FILE_RESUME_OFFSET` (`offset = existingBytes`).
     - The sender skips `offset` bytes on its `InputStream` (`skipFully(offset)`) and streams only the remaining bytes, while the receiver appends to the `.part` file and continues its `SHA-256` calculation from the partial file before finalizing to `Downloads/ShareLy`.
  3. **Local Web Portal Upload Resume:**
     - Support `X-File-Id` and `X-Resume-Offset` headers on `/api/upload` so if a browser upload is interrupted and retried within the same session, the server appends from the exact saved byte offset.

---

### Feature E: Quick Voice Note Drop (1-Tap Ephemeral Audio Message)
- **Goal:** Allow users to record and drop a quick voice message (up to 2 minutes) alongside text notes in the Clipboard / Quick Drop sheet and Online P2P without creating clutter in `Downloads`.
- **Architecture:**
  1. **Hold-to-Record UI (`ClipboardActivity` / Bottom Sheet & `Online` Tab):**
     - Add a circular emerald microphone **`Hold to Record`** button (`RECORD_AUDIO` runtime permission requested cleanly on first tap) next to the text input box.
     - While holding, show a pulsing amber/emerald waveform indicator, live recording timer (`00:04`), and slide-to-cancel hint; releasing sends the compressed `.m4a` (`AAC`, `64 kbps`) voice note immediately from `cacheDir/voice_notes/`.
  2. **Playback & Ephemeral Cleanup:**
     - **Web Portal (`KtorFileServer` + `assets/web/`):** Serve voice notes via `/api/voice-notes` and render them as sleek playable audio bubbles (`<audio controls>`) inside the browser's Clipboard/Messages panel.
     - **App-to-App (Nearby & Online P2P):** Transmit via `VOICE_NOTE` frame and display an inline playable audio card (Play/Pause + progress bar + optional `Save` icon) in the receiving app. All cached voice notes are automatically wiped when the sharing session stops.

---

## 3. Sequential Execution Phases (For Step-by-Step Implementation)

Execute these phases **one phase per prompt** in strict order:

- **Expansion Phase 1 — Whole Folder Transfer, Smart Auto-Sort Folders & Duplicate Shield:**
  - Implement recursive folder picking (`OpenDocumentTree`) with `relativePath` preservation across `localQueue`, `onlineQueue`, `MediaStore.Downloads`, and Web Portal ZIP downloads.
  - Add `Auto-Sort Incoming Files` (`Photos`, `Videos`, `Documents`, `Apps`, `Archives`) and `Duplicate Shield` (`Skip`, `Keep Both`, `Replace`) in `Settings` and the incoming save pipeline.
  - Verify with `./gradlew testDebugUnitTest` and `./gradlew assembleDebug`.

- **Expansion Phase 2 — View-Once Protected Share & Quick Voice Note Drop:**
  - Implement `View-Once` toggle on `Send` and `Online`, enforcing download-free browser viewing and `FLAG_SECURE` auto-deleting in-app viewing.
  - Implement `Hold to Record` Quick Voice Note Drop (`M4A/AAC`) across Clipboard/Local Portal and Online/Nearby App-to-App sessions with inline playback and session cleanup.
  - Verify with `./gradlew testDebugUnitTest` and `./gradlew assembleDebug`.

- **Expansion Phase 3 — Auto-Resume for Interrupted Large Transfers & Copy Polish:**
  - Implement `.part` file byte-offset checkpointing (`FILE_RESUME_OFFSET` & `X-Resume-Offset`) across `WebRtcP2PManager`, `NearbyTransferClient`, and `KtorFileServer` so interrupted large transfers resume seamlessly from where they stopped.
  - Update `About` (**How It Works**) and `Privacy Policy` in warm, non-technical language to cover all five new features.
  - Verify with `./gradlew testDebugUnitTest` and `./gradlew assembleDebug`.



---

# ShareLy — Phase III Polish: Quick Settings Tile, Launcher Shortcuts & Smart Idle Auto-Off (`come.sharely.share`)

> **STATUS NOTE FOR AGENT:** All features listed above in this document (System Share Sheet integration, Orbital Nearby Radar & 1-Tap App-to-App Local Transfer, Web Portal Live Thumbnails & Streaming Preview, Whole Folder Transfer, Smart Auto-Sort & Duplicate Shield, View-Once Protected Share, Quick Voice Note Drop, and Auto-Resume) are **already implemented and verified**. Do NOT re-implement or break any existing feature above; build cleanly on top of the current codebase.

## 1. Overview & Strict Guardrails
Add two high-convenience, zero-cost utility features to **ShareLy** (`come.sharely.share`):

1. **Notification Panel Quick Settings Tile (1-Tap Start) & App Icon Long-Press Shortcuts**
2. **Smart Idle Auto-Off Timer (Battery Saver for Local Sharing)**

### Mandatory Design & Build Guardrails
- **Obsidian-Emerald Design System:** `#08100C` background, `#101E17` primary cards, `#14261D` / `#1B3226` elevated pills, `#10B981` emerald primary (`#022C22` on-primary), `#F59E0B` amber secondary, `#F87171` coral error/warning, `#ECFDF5` primary text, `#94B5A4` secondary text, `BouncyTap` micro-interactions, and `1.5dp` borders restricted exclusively to text inputs.
- **Zero Technical Jargon in User Copy:** Never expose internal Android/protocol terms (`TileService`, `Ktor`, `WebRTC`, `Firebase`, `mDNS`, `HTTP`, `MediaStore`, `SHA-256`) in any UI label, notification text, `About`, or `Privacy Policy`.
- **Debug Build Only:** Verify with `./gradlew testDebugUnitTest` and `./gradlew assembleDebug`. Do NOT build a release APK or AAB, and do NOT attempt to run emulator or connected device tests.

---

## 2. Feature Specifications

### Feature 1: Notification Panel Quick Settings Tile & Launcher Long-Press Shortcuts
- **Goal:** Let users toggle Local Sharing on or off directly from Android's pull-down Quick Settings panel without opening the app, and jump straight to `Send Local`, `Send Online`, or `Scan QR` by long-pressing the ShareLy app icon.
- **Architecture:**
  1. **Quick Settings Tile (`ShareLyQuickTileService.kt` extending `android.service.quicksettings.TileService`):**
     - Declare in `AndroidManifest.xml` with `android:permission="android.permission.BIND_QUICK_SETTINGS_TILE"`, `android:exported="true"`, label `"ShareLy"`, and a crisp monochrome white vector icon (`ic_sharely_tile.xml`) suitable for Android's Quick Settings shade.
     - **State Sync:** Observe local sharing active state so the tile reflects reality at all times:
       - Active: `Tile.STATE_ACTIVE`, subtitle (on API 29+) `"Sharing Active"` (or active local port/status).
       - Inactive: `Tile.STATE_INACTIVE`, subtitle `"Tap to start"`.
       - Call `TileService.requestListeningState(context, ComponentName(context, ShareLyQuickTileService::class.java))` whenever local sharing starts or stops inside `ShareForegroundService` / `MainActivity`.
     - **1-Tap Toggle (`onClick`):**
       - If local sharing is currently OFF: start local sharing directly via `ShareForegroundService` (using `unlockAndRun` if the device is locked) and update the tile to `Tile.STATE_ACTIVE`. If a required runtime permission is missing on first launch, gracefully open `MainActivity` via `startActivityAndCollapse(...)` to complete setup.
       - If local sharing is currently ON: stop local sharing cleanly and update the tile to `Tile.STATE_INACTIVE`.
  2. **App Launcher Long-Press Shortcuts (`res/xml/shortcuts.xml` + `MainActivity.kt`):**
     - Register `android.app.shortcuts` metadata on `MainActivity` providing three instant launcher shortcuts:
       - **`Send Local`** (`shortcut_send_local`): Opens `MainActivity` directly on the `Send` tab.
       - **`Send Online`** (`shortcut_send_online`): Opens `MainActivity` directly on the `Online` tab (`Send Online`).
       - **`Scan QR`** (`shortcut_scan_qr`): Opens `MainActivity` and launches the QR scanner immediately.

---

### Feature 2: Smart Idle Auto-Off Timer (Battery Saver)
- **Goal:** Automatically turn off Local Sharing after a user-selected period of inactivity so forgetting to turn it off never drains battery in the background.
- **Architecture:**
  1. **Settings Persistence (`SettingsManager.kt`):**
     - Add `idleAutoOffMinutes: StateFlow<Int>` backed by `SharedPreferences`, defaulting to **`15`** minutes, supporting **`10`**, **`15`**, **`30`**, and **`0`** (`Never`).
  2. **Settings Screen Control (`SettingsActivity` + `activity_settings.xml`):**
     - Add a borderless `#101E17` card in `Settings` titled **`Auto-Stop When Idle`** with plain-language description: *"Automatically turns off local sharing if no files are being sent or received to save battery."*
     - Provide a clean horizontal pill selector (`BouncyTap`): **`10 min`**, **`15 min`** (Default), **`30 min`**, and **`Never`**.
  3. **Activity-Aware Idle Watchdog (`ShareForegroundService.kt` & `KtorFileServer.kt`):**
     - Track `lastLocalActivityEpochMs` and `activeLocalTransfersCount` cleanly:
       - Reset the idle timer whenever local sharing starts, files are queued/published, a browser or nearby ShareLy phone connects or polls the portal, a file/folder/voice note is uploaded/downloaded/previewed, or clipboard text is sent.
       - **Never time out mid-transfer:** While `activeLocalTransfersCount > 0` (any upload, download, ZIP stream, or nearby app-to-app transfer is in progress), pause/reset the idle countdown.
     - While `isLocalSessionActive == true` and `idleAutoOffMinutes > 0`, check every `15 seconds` inside `ShareForegroundService`:
       - Once `(now - lastLocalActivityEpochMs) >= idleAutoOffMinutes * 60_000L` with zero active transfers, automatically stop the local portal & nearby discovery (keeping any active Online P2P session untouched!), post a brief non-technical info notification (*"Local sharing turned off after 15 min of inactivity"*), and update the Quick Settings Tile to inactive.
  4. **About Page Mention (`AboutActivity.kt`):**
     - Add a short, plain-language highlight in `About` noting the **Quick Settings Tile** (1-tap start from the phone's notification shade) and **Smart Battery Saver** (auto-stop when idle).
