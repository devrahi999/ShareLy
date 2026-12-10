# Project Plan: ShareLy (Local Wi-Fi & Hotspot File Transfer)

## 1. Project Overview
**ShareLy** is a 100% native Android (Kotlin + XML) local file-sharing and clipboard-sync utility. It turns the Android device into a high-speed local HTTP server so users can transfer files, folders, and text between **Android, Windows/Mac/Linux PCs, and iOS/iPadOS devices** over Wi-Fi or Mobile Hotspot—with **zero internet usage** and **no app installation required on the receiving device**.
**Android package / namespace:** `com.sharely.share`. Minimum SDK 24; target SDK 35.


### Core Value Propositions
* **Cross-Platform via Browser:** Works with any device that has Chrome, Safari, Edge, or Firefox.
* **Offline Hotspot Support:** Works outdoors or while traveling using the Android phone's built-in Mobile Hotspot.
* **Zero Cloud / Zero Compression:** Full Wi-Fi LAN speeds (20–50 MB/s) with original file quality.
* **Instant Clipboard & Link Sync:** Two-way real-time text/URL transfer between phone and PC/iPhone.

---

## 2. UI/UX Design System & Strict Theme Rules

The native dashboard follows the Obsidian-Emerald reference in `demo/design.md`. `demo/` is reference material only: it is not packaged, loaded into a WebView, or served by the LAN dashboard. Use Syne for headings, Plus Jakarta Sans for copy, and JetBrains Mono for addresses and telemetry. Bundle each font and its license for offline use.

### Strict Visual Guardrails
1. **100% Solid Surfaces Only:** Strictly NO glassmorphism, NO liquid glass, NO translucent/blurred backgrounds, NO pastel-tinted transparent cards or buttons.
2. **Container Styling:** Use `20dp` popup and hero corners, `16dp` cards, `12dp` action rows, and full-radius pills. Keep `16dp` page margins and `12dp` bento gutters. Surface hierarchy comes from opaque tonal fills, not decorative borders.
3. **Input-Only Borders:** The `1.5dp` solid stroke is exclusive to text inputs (`EditText` on Android, text inputs on the web).
4. **Tactile Feedback (`BouncyTap`):** Interactive views scale to `0.95f` in `120ms` on press and spring to `1.0f` in `120ms` on release/cancel, without consuming clicks or scrolling.
5. **Custom Controls:** Use `SolidPillToggle` for PIN and screen-awake preferences, a segmented pill for theme, and the power orb for the server.
6. **Motion:** Switches and dock selection use `120ms`; popup entry/exit uses `220ms`/`140ms`. Keep the idle states still and pause the radar, loader, and shimmer while hidden.

### Native Color Palette

Dark layers step from `#08100C` through `#0E1A14`, `#101E17`, `#14261D`, and `#1B3226`. Emerald `#10B981` identifies active controls, `#00C875` highlights live telemetry, and amber `#F59E0B` accents the PIN and transfer states. Light mode retains emerald `#00A859` and uses darker green for legible status text. Android color tokens live in `app/src/main/res/values/colors.xml` and `app/src/main/res/values-night/colors.xml`.

> **QR Code Contrast Rule:** Regardless of Light or Dark mode, the ZXing QR code must always render in pure black (`#000000`) inside a solid pure white (`#FFFFFF`) padded square so iOS and Android cameras scan it instantaneously.

---

## 3. Cross-Platform Working Mechanism

### Network Connection Modes
1. **Same Wi-Fi Router:** Both devices connect to the same home/office Wi-Fi.
2. **Offline Mobile Hotspot (Zero Data):** Sender turns on Android Personal Hotspot $\rightarrow$ Receiver (PC, iPhone, or Android) connects to that Hotspot $\rightarrow$ Local IP (`192.168.43.1` or `192.168.x.1`) is automatically detected.

### Device-to-Device Flows
* **Android $\leftrightarrow$ Windows / macOS / Linux PC:**
  1. User taps **Start Sharing** on Android and selects files.
  2. User scans QR code or enters `http://192.168.x.x:8080` in PC browser.
  3. PC browser loads the responsive Web Dashboard: user can download single files, download all as a streamed `.zip`, drag-and-drop PC files to upload to Android, or sync clipboard text.
* **Android $\leftrightarrow$ iPhone / iPad (iOS / iPadOS):**
  1. iPhone user opens the built-in **Camera app** and points it at the Android QR code $\rightarrow$ taps the Safari banner.
  2. Safari opens the mobile-optimized Web Dashboard.
  3. **iPhone $\rightarrow$ Android:** Tap **Choose Files**, select from Photo Library or Files, and tap **Confirm & Send**. ShareLy saves to `Downloads/ShareLy` with Auto-save on, or waits for review in its private cache.
  4. **Android $\rightarrow$ iPhone:** Tap "Download" $\rightarrow$ server sends `Content-Disposition: attachment` header so Safari downloads the file directly into the iPhone **Files** app (`Downloads` folder) instead of streaming it in-tab.
* **Android $\leftrightarrow$ Android:**
  * **Option A (No App Needed on Receiver):** Receiver scans QR via Camera/Google Lens and transfers via Chrome.
  * **Option B (Built-in Scanner):** Receiver opens ShareLy $\rightarrow$ taps **Scan QR** $\rightarrow$ scans sender's QR $\rightarrow$ opens the same dashboard in a browser.

---

## 4. Android App Shell & UX Flow

### Fixed chrome (`MainActivity`)
* The header shows the brand and the real Wi-Fi or hotspot state. Tap the network pill for recent browser tabs.
* The floating `CustomBottomNavView` has **Home**, **Send**, **Online**, **History**, and **Settings**. An emerald capsule highlights both the selected label and icon. `ViewFlipper` retains each screen’s view state. Online is optional and uses a separate room lifecycle; see [`online_plan.md`](online_plan.md).

### Home — Portal Controls
* The `128dp` tonal power orb starts or stops sharing. A terminal pill shows the actual bound address with Copy; **QR** opens a custom popup with a white QR frame, current PIN status, and Share Link. Home also exposes **Scan QR** and **Clipboard**.
* The browser summary counts tabs with a recent authorized workspace poll and displays measured throughput when available. It is not a device-discovery list. Browser IDs are ephemeral, expire after inactivity, and reset on PIN policy changes.

### Send — File Queue
* The progress ring reads session byte counters. Show a percentage only when a reliable content total is known. Photos and Videos use filtered Android Photo Picker; Documents and Archives use SAF. The queue shows file count and known size, a removable preview, and **Manage** for the full queue. **Share queued files** opens the portal controls so the other device can download them.

### Clipboard — Two-Way Sync
* The composer has one bordered multiline input and Send action. A separate incoming panel shows a loading skeleton while connecting, a clear empty state, and a one-tap Copy action when text arrives. The clipboard repository keeps independent timestamped messages for each direction.

### History — Transfer Logs
* `All` / `Received` / `Sent` pill filters, a transferred-byte summary, local-date groups, matching empty states, and solid list skeletons. Room stores completed transfers. **Open** uses the local source or saved upload; a streamed ZIP records one row per source file. **Clear History** confirms before removing records, never files.

### Settings — Preferences
* Preferred port (`1024–65535`, default `8080`, fallback `8081–8090` if the preferred port is occupied); PIN lock (off by default) with an auto-generated 4-digit PIN shown when enabled; read-only save path (`Internal Storage/Downloads/ShareLy`); Auto-save incoming files (on by default); Keep Screen Awake (on by default); System / Light / Dark theme selector. These settings persist across launches.
* **About & Legal** below **Clear Transfer History** links to the native **About ShareLy** and **Privacy Policy** screens.

**Home → Scan QR** opens CameraX + ZXing with runtime camera permission, emerald framing, and a flashlight toggle when supported. Only ShareLy’s local IPv4 dashboard URLs are handed off to a browser.

---

## 5. Browser Web Dashboard Design (`assets/web/`)

The separately served web interface (`index.html`, `style.css`, `app.js`) uses a single column below 900px and two columns from 900px. It runs in a browser, not inside the Android app, and stays dark independently of the phone’s appearance setting.

### Web Dashboard Sections
1. **Top Navigation Bar:** ShareLy emblem and local access status. `logo_sly.png` is also the offline favicon.
2. **PIN Verification (If PIN is enabled):** A solid **Unlock** dialog replaces the workspace until verified. It stores the session token in `sessionStorage` and clears shared content when the server returns `401`.
3. **Two-Way Clipboard Sync Box:**
   * Displays latest text sent from the Android phone with a **Copy Text** button.
   * Bordered textarea + **Send to Phone** button to push links/notes straight to the Android screen.
4. **Upload to Phone Card:**
   * Drag-and-drop or browse for files, then review the removable preview before **Confirm & Send**.
   * A progress ring shows percentage, bytes sent, and live speed. Completed deliveries appear in **Sent in This Session** until the tab is refreshed or closed.
5. **Available Files from Phone Card:**
   * Lists confirmed files with extension badges and individual **Download** buttons. Long filenames wrap within the row without shrinking the controls.
   * **Download All (.zip)** appears when two or more files are published.
6. **iOS / Mobile Screen Wake Lock:** Use `navigator.wakeLock.request('screen')` during active transfers where the browser and connection support it. Ordinary LAN HTTP is generally not a secure context, so browsers can decline wake lock.

---

## 6. Technical Stack & Backend Architecture

### Libraries & Dependencies
* **Language & UI:** Kotlin, XML Layouts, ViewBinding, Kotlin Coroutines & Flow.
* **Embedded HTTP Server:** `io.ktor:ktor-server-core` + `io.ktor:ktor-server-cio` + `io.ktor:ktor-server-content-negotiation` + `kotlinx-serialization-json`.
* **Local Database:** `Room DB` (with KSP) for persistent transfer history.
* **QR & Camera:** `com.google.zxing:core` (QR generation) + `CameraX` (optional receiver scanner).

### Ktor Server API Endpoints
* **Phase 2:** `GET /`, `/style.css`, `/app.js`, `/logo_sly.png`, and `/fonts/…` serve allow-listed assets. `GET /api/status` reports whether a PIN is required; `POST /api/auth` verifies the current PIN with throttled retries and issues a 30-minute in-memory session token. `GET /api/files` returns metadata for confirmed files, never document URIs. `GET /api/clipboard` returns the latest phone message and `POST /api/clipboard` delivers a bounded message to the phone. The browser polls while visible. Clipboard and file metadata require the session token when PIN protection is enabled. Stopping the service clears the shared clipboard messages.
* **Phase 3:** `GET /api/download/{id}` streams a confirmed document in 32 KB chunks with an exact `Content-Length` and Unicode attachment filename. If the provider doesn’t report a size, count the bytes and reopen the document. `GET /api/download-zip` streams `ShareLy_Bundle.zip` using `ZipOutputStream` without a temporary archive. `POST /api/upload` streams up to 100 files and 8 GiB per batch, and discards unfinished uploads. The foreground notification shows active transfer progress.
* **Phase 4:** When PIN lock is on, protected API requests use `X-Auth-Token`. Downloads also accept `?token=...` for native browser attachment links. Bearer headers and download-scoped cookies remain supported for compatibility. PIN changes revoke outstanding tokens.

### Stability & Play Console Compliance
* **No `MANAGE_EXTERNAL_STORAGE`:** Use Android Photo Picker, SAF, and `MediaStore.Downloads` for uploads on API 29+. API 24–28 can save uploads to the public Downloads folder with the legacy storage permission.
* **Background Execution:** User-initiated `ShareForegroundService` (`dataSync`) owns the CIO server, ongoing notification with Stop, and scoped wake/Wi-Fi locks. Stop and Android's foreground-service timeout release all resources. If the bound address disappears, end the session rather than advertising a stale QR code.
* **LAN HTTP only:** Resolve a private IPv4 from Wi-Fi link properties or a local hotspot interface. Bind CIO to that one address, not a wildcard, and validate request Host/Origin. Do not turn on Android-wide client cleartext traffic. PIN controls access but does not encrypt HTTP; use trusted local networks.

### Implementation milestones
1. **Phase 1 — Studio dashboard:** Redesign the native shell, animations, tabs, pickers, settings, simulated startup/QR, and clipboard preview. Verify the debug build before replacing simulation with a real service.
2. **Phase 2 — Live LAN foundation:** Introduce `NetworkUtils`, `ShareForegroundService`, Ktor CIO, live ZXing connection QR, and the responsive browser dashboard with PIN pairing, clipboard sync, and staged metadata. Verify the debug build and API behavior.
3. **Phase 3 — File transfers and clipboard:** Add individual and ZIP downloads, browser uploads, native queue management, and timestamped clipboard sync. Verify the debug build and pause for device testing.
4. **Phase 4 — Trust and app transfer:** Persistent settings, browser PIN unlock, Room transfer logs, CameraX receiver scanner, installation-aware APK/APKS exports, onboarding, transfer confirmations, and manual incoming review.
5. **Phase 5 — ShareLy release:** Rebrand to `com.sharely.share`; add the custom launcher icons, in-app branding, web favicon, About and Privacy Policy, and mobile filename layout fixes. Build and verify a signed, minified APK and AAB with R8 and resource shrinking enabled. Wi-Fi, hotspot, camera, Safari, and legacy storage still need separate device coverage.

---

## 7. Project Folder Structure

```text
app/src/main/
├── assets/
│   └── web/
│       ├── index.html          # Responsive Mobile & PC Web Dashboard
│       ├── style.css           # Obsidian-Emerald Web Styles
│       ├── app.js              # Pairing, clipboard sync, and file transfers
│       └── logo_sly.png        # ShareLy emblem and favicon
├── java/com/sharely/share/
│   ├── data/
│   │   ├── db/                 # Room Database, TransferEntity, TransferDao
│   │   └── repository/         # FileQueueRepository, ClipboardRepository
│   ├── server/
│   │   ├── KtorFileServer.kt   # CIO server, pairing, web assets & API routes
│   │   ├── ZipStreamer.kt      # On-the-fly ZIP streaming
│   │   └── NetworkUtils.kt     # Wi-Fi & Hotspot IPv4 address resolver
│   ├── service/
│   │   └── ShareForegroundService.kt
│   ├── ui/
│   │   ├── legal/              # Native About and Privacy Policy screens
│   │   ├── main/               # MainActivity, five tab layouts, queue manager, QR renderer
│   │   ├── scanner/            # ScannerActivity (App-to-App QR receiver)
│   │   └── view/               # BouncyTap, SolidPillToggle, CustomBottomNavView,
│   │                           # RadarPulseView, SmartWaveLoader, SkeletonShimmerView
│   └── ShareLyApp.kt
└── res/
    ├── layout/                 # XML layouts (ViewBinding)
    ├── mipmap-*/               # Adaptive and legacy ShareLy launcher icons
    ├── values/                 # Light theme colors, strings, styles
    ├── values-night/           # Dark theme solid colors
    └── xml/                    # FileProvider paths and network security configuration
```
