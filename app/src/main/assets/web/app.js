"use strict";

const element = (id) => document.getElementById(id);
const panels = ["waiting", "pairing", "workspace"];
const pinDialog = element("pairing");
const pinInput = element("pin");
const unlock = element("pair-submit");
const draft = element("outgoing");
const incoming = element("incoming-text");
const filePicker = element("upload-picker");
const dropZone = element("upload-drop");
const chooseFiles = element("choose-files");
const confirmUpload = element("confirm-upload");
const uploadProgress = element("upload-progress");
const cancelUpload = element("cancel-upload");
const previewDialog = element("media-preview");
const previewStage = element("preview-stage");
const closePreviewButton = element("close-preview");
const previewDownload = element("preview-download");
const pageBack = element("preview-previous");
const pageForward = element("preview-next");
const nativeDialog = typeof previewDialog.showModal === "function";
const number = new Intl.NumberFormat(undefined, { maximumFractionDigits: 1 });
const decimals = new Intl.NumberFormat(undefined, { maximumFractionDigits: 2 });
const sentTime = new Intl.DateTimeFormat(undefined, { hour: "numeric", minute: "2-digit" });
const SESSION_TOKEN_KEY = "smartshare_token";
const UPLOAD_SESSION_KEY = "sharely_pending_upload";
const MAX_UPLOAD_FILES = 100;
const MAX_UPLOAD_BYTES = 8 * 1024 ** 3;
const UPLOAD_LIMIT = "Choose up to 100 files and 8 GiB per upload.";
const RING_LENGTH = 2 * Math.PI * 26;
const DOWNLOAD_GRACE_MS = 6000;
// In-memory tab ID for the phone's recent-browser list. It grants no access.
const tabId = globalThis.crypto?.getRandomValues
    ? Array.from(crypto.getRandomValues(new Uint8Array(12)), (byte) => byte.toString(16).padStart(2, "0")).join("")
    : null;
let token = readSessionToken();
let accessRevision = 0;
let pendingSync;
let syncTimer;
let pairing = false;
let sending = false;
let fileVersion = "";
let incomingTimestamp = null;
let selectedFiles = [];
const sessionSentFiles = [];
let uploadRequest = null;
let savedUpload = readSavedUpload();
let uploadHideTimer;
let activeDownloads = 0;
let downloadWakeUntil = 0;
let downloadWakeTimer;
let downloadToastTimer;
let screenLock = null;
let requestingWakeLock = false;
let openPreview;
let voiceVersion = "";

function readSessionToken() {
    try {
        const saved = sessionStorage.getItem(SESSION_TOKEN_KEY);
        return saved && saved.trim() ? saved.trim() : null;
    } catch (_) {
        return null;
    }
}

function saveSessionToken(nextToken) {
    token = typeof nextToken === "string" ? nextToken.trim() || null : null;
    try {
        if (token) sessionStorage.setItem(SESSION_TOKEN_KEY, token);
        else sessionStorage.removeItem(SESSION_TOKEN_KEY);
    } catch (_) {
        /* Session-only memory fallback. */
    }
}

function downloadUrl(basePath) {
    return token ? `${basePath}?token=${encodeURIComponent(token)}` : basePath;
}

async function request(path, { body, authenticated = false, storeAttachmentCookies = false, auth = token, keepalive = false } = {}) {
    const headers = { Accept: "application/json" };
    if (body !== undefined) headers["Content-Type"] = "application/json";
    if (authenticated && auth) headers["X-Auth-Token"] = auth;
    if (tabId && path === "/api/files") headers["X-SmartShare-Tab"] = tabId;
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 4500);
    try {
        const response = await fetch(path, {
            method: body === undefined ? "GET" : "POST",
            headers, body: body === undefined ? undefined : JSON.stringify(body),
            cache: "no-store", credentials: storeAttachmentCookies ? "same-origin" : "omit",
            redirect: "error", signal: controller.signal, keepalive,
        });
        const contentType = response.headers.get("Content-Type") || "";
        const data = response.ok && contentType.includes("application/json") ? await response.json() : null;
        return { response, data };
    } finally {
        clearTimeout(timeout);
    }
}

function showPanel(id, state, description) {
    for (const name of panels) element(name).hidden = name !== id;
    element("connection-state").dataset.state = state;
    setText("connection-label", description);
}

function setText(id, text) {
    const view = element(id);
    if (view.textContent !== text) view.textContent = text;
}

function setFeedback(id, text, error = false) {
    element(id).dataset.error = String(error);
    setText(id, text);
}

function requirePairing(message) {
    // A prior poll may still be finishing with a now-invalid token.
    accessRevision += 1;
    saveSessionToken(null);
    saveUpload(null);
    renderSelectedFiles();
    showPairing(message);
}

function showPairing(message = "") {
    const wasHidden = pinDialog.hidden;
    if (wasHidden || message) {
        pinInput.value = "";
        setFeedback("pair-feedback", message);
    }
    showPanel("pairing", "locked", "PIN Locked");
    renderIncoming("");
    renderFiles([]);
    renderVoiceNotes([]);
    uploadRequest?.abort();
    resetDownloadWake();
    if (wasHidden) pinInput.focus({ preventScroll: true });
}

function showOffline() {
    renderIncoming("");
    renderFiles([]);
    renderVoiceNotes([]);
    resetDownloadWake();
    if (uploadRequest && !element("workspace").hidden) {
        element("connection-state").dataset.state = "offline";
        setText("connection-label", "Reconnecting");
        return; // Keep the upload and its Cancel button visible during a retry.
    }
    const wasPairing = !pinDialog.hidden;
    element("waiting-title").textContent = "Connection lost";
    element("waiting-detail").textContent = "Check that sharing is on and that both devices are on the same network.";
    element("skeleton").hidden = true;
    element("retry").hidden = false;
    showPanel("waiting", "offline", "Offline");
    if (wasPairing) element("retry").focus({ preventScroll: true });
}

async function loadWorkspace(revision) {
    const status = await request("/api/status");
    if (document.hidden || revision !== accessRevision) return;
    if (!status.response.ok || typeof status.data?.pinRequired !== "boolean") throw new Error("No session");
    const { pinRequired, deviceName } = status.data;
    if (!pinRequired && token) saveSessionToken(null);
    if (pinRequired && !token) {
        showPairing();
        return;
    }
    const [clipboard, files, voices] = await Promise.all([
        request("/api/clipboard", { authenticated: true }),
        request("/api/files", { authenticated: true }),
        request("/api/voice-notes", { authenticated: true }),
    ]);
    if (document.hidden || revision !== accessRevision) return;
    if ([clipboard, files, voices].some(({ response }) => response.status === 401)) {
        requirePairing("Enter the current 4-digit PIN to unlock.");
        return;
    }
    if (!clipboard.response.ok || !files.response.ok || typeof clipboard.data?.text !== "string" || !Array.isArray(files.data)) {
        throw new Error("Workspace unavailable");
    }
    renderIncoming(clipboard.data.text, clipboard.data.timestamp);
    renderFiles(files.data);
    renderVoiceNotes(Array.isArray(voices.data) ? voices.data : []);
    activeDownloads = Number(files.response.headers.get("X-SmartShare-Downloads")) || 0;
    if (!activeDownloads && Date.now() >= downloadWakeUntil) downloadWakeUntil = 0;
    updateScreenWake();
    setText("device-name", (typeof deviceName === "string" && deviceName.trim()) || "your phone");
    const moveFocus = !pinDialog.hidden || document.activeElement === element("retry");
    showPanel("workspace", pinRequired ? "verified" : "open", pinRequired ? "PIN Verified" : "Open Access");
    if (moveFocus) element("upload-title").focus({ preventScroll: true });
}

function sync() {
    if (!pendingSync) {
        const revision = accessRevision;
        pendingSync = loadWorkspace(revision).catch(() => {
            if (!document.hidden && revision === accessRevision) showOffline();
        }).finally(() => { pendingSync = null; });
    }
    return pendingSync;
}

document.addEventListener("keydown", (event) => {
    if (pinDialog.hidden || event.key !== "Tab") return;
    const last = unlock.disabled ? pinInput : unlock;
    const focus = document.activeElement;
    if (!pinDialog.contains(focus) || focus === (event.shiftKey ? pinInput : last)) {
        event.preventDefault();
        (event.shiftKey ? last : pinInput).focus();
    }
});

element("pair-form").addEventListener("submit", async (event) => {
    event.preventDefault();
    if (pairing || !/^[0-9]{4}$/.test(pinInput.value)) return;
    const pin = pinInput.value;
    pairing = unlock.disabled = true;
    setText("pair-submit", "Unlocking…");
    setFeedback("pair-feedback", "");
    try {
        if (pendingSync) await pendingSync;
        const { response, data } = await request("/api/auth", { body: { pin }, storeAttachmentCookies: true });
        if (response.ok) {
            saveSessionToken(data?.token || null);
            pinInput.value = "";
            await sync();
        } else if (response.status === 401) {
            setFeedback("pair-feedback", "That PIN didn’t match. Check the PIN on your phone.", true);
            pinInput.select();
        } else if (response.status === 429) {
            const retrySeconds = Number(response.headers.get("Retry-After")) || 30;
            setFeedback("pair-feedback", `Too many attempts. Try again in ${retrySeconds} seconds.`, true);
        } else {
            setFeedback("pair-feedback", "Couldn’t unlock. Try again.", true);
        }
    } catch (_) {
        showOffline();
    } finally {
        pairing = unlock.disabled = false;
        setText("pair-submit", "Unlock");
    }
});

element("clipboard-form").addEventListener("submit", async (event) => {
    event.preventDefault();
    const text = draft.value;
    const submit = element("send");
    if (sending) return;
    if (!text.trim()) {
        setFeedback("send-feedback", "Enter some text to send.", true);
        return;
    }
    sending = submit.disabled = true;
    setFeedback("send-feedback", "");
    const revision = accessRevision;
    try {
        const { response } = await request("/api/clipboard", { body: { text }, authenticated: true });
        if (response.status === 401) {
            if (revision === accessRevision) requirePairing("Enter the current PIN, then send your message again.");
        } else if (response.ok) {
            if (draft.value === text) draft.value = "";
            setFeedback("send-feedback", "Sent to your phone.");
        } else {
            setFeedback("send-feedback", "Couldn’t send. Your text is still here.", true);
        }
    } catch (_) {
        setFeedback("send-feedback", "Couldn’t send. Your text is still here.", true);
        if (revision === accessRevision) showOffline();
    } finally {
        sending = submit.disabled = false;
    }
});

function renderIncoming(text, timestamp = null) {
    if (incoming.textContent !== text) {
        incoming.textContent = text;
        element("copy-feedback").textContent = "";
    }
    if (incomingTimestamp !== timestamp) element("copy-feedback").textContent = "";
    incomingTimestamp = timestamp;
    incoming.hidden = !text;
    element("incoming-empty").hidden = Boolean(text);
    element("copy").disabled = !text;
}

function renderVoiceNotes(notes) {
    const latest = JSON.stringify({ notes, token });
    if (latest === voiceVersion) return;
    voiceVersion = latest;
    const list = element("voice-notes");
    const retained = new Map(Array.from(list.children, (row) => [row.dataset.id, row]));
    const keep = new Set();
    for (const note of notes) {
        if (typeof note.id !== "string") continue;
        const path = downloadUrl(`/api/voice-notes/${encodeURIComponent(note.id)}`);
        let row = retained.get(note.id);
        if (row?.dataset.path === path) {
            keep.add(row);
            continue;
        }
        row = document.createElement("div");
        row.className = "voice-bubble";
        row.dataset.id = note.id;
        row.dataset.path = path;
        const label = document.createElement("strong");
        label.textContent = "Voice note from your phone";
        const audio = document.createElement("audio");
        audio.controls = true;
        audio.preload = "none";
        audio.setAttribute("aria-label", label.textContent);
        restrictPlayback(audio);
        audio.addEventListener("contextmenu", (event) => event.preventDefault());
        audio.addEventListener("play", () => {
            list.querySelectorAll("audio").forEach((other) => { if (other !== audio) other.pause(); });
        });
        audio.src = path;
        row.append(label, audio);
        list.append(row);
        keep.add(row);
    }
    for (const row of retained.values()) {
        if (keep.has(row)) continue;
        clearMedia(row.querySelector("audio"));
        row.remove();
    }
    list.hidden = !keep.size;
}

function fileSize(bytes) {
    if (!Number.isFinite(bytes) || bytes < 0) return "Size unavailable";
    const units = ["B", "KB", "MB", "GB", "TB", "PB", "EB"];
    let unit = 0;
    while (bytes >= 1000 && unit < units.length - 1) { bytes /= 1000; unit += 1; }
    return `${number.format(bytes)} ${units[unit]}`;
}

function fileCategory(extension, mimeType) {
    if (/^(zip|rar|7z|tar|tgz|gz|bz2|xz)$/.test(extension)) return "Archive";
    if (extension === "apk" || extension === "apks") return "Android app";
    if (/^(mov|mp4|m4v|mkv|webm)$/.test(extension)) return "Video";
    if (/^(dng|raw|jpe?g|png|heic|webp|gif)$/.test(extension)) return "Image";
    if (/^(mp3|m4a|wav|flac|ogg)$/.test(extension)) return "Audio";
    if (/^(pdf|docx?|xlsx?|pptx?|odt|rtf|txt|csv)$/.test(extension)) return "Document";

    const mime = typeof mimeType === "string" ? mimeType.toLowerCase().split(";", 1)[0].trim() : "";
    if (/^application\/(zip|gzip|vnd\.rar|x-(zip-compressed|rar-compressed|7z-compressed|tar|bzip2|xz))$/.test(mime)) return "Archive";
    if (mime === "application/vnd.android.package-archive") return "Android app";
    if (mime.startsWith("video/")) return "Video";
    if (mime.startsWith("image/")) return "Image";
    if (mime.startsWith("audio/")) return "Audio";
    if (mime.startsWith("text/") || mime === "application/pdf") return "Document";
    return "File";
}

function renderFileLabel(row, filename, mimeType) {
    const extension = /\.([a-z0-9]{1,5})$/i.exec(filename)?.[1].toLowerCase() || "";
    const category = fileCategory(extension, mimeType);
    const splitBundle = extension === "apks";
    const appBadge = splitBundle ? "APKS" : category === "Android app" ? "APK" : "";
    const badge = row.querySelector(".file-badge");
    badge.dataset.archive = String(category === "Archive");
    badge.dataset.app = appBadge.toLowerCase();
    badge.textContent = appBadge || extension.toUpperCase() || (category === "Archive" ? "ARC" : "FILE");
    const nameLabel = row.querySelector(".file-name");
    nameLabel.textContent = filename;
    nameLabel.title = filename;
    return { category, splitBundle };
}

function renderFiles(files) {
    const latest = JSON.stringify({ files, token });
    if (fileVersion === latest) return;
    fileVersion = latest;
    const previewRevoked = openPreview && (openPreview.token !== token ||
        !files.some((file) => file.id === openPreview.id && file.viewState !== "used"));
    if (previewRevoked) closePreview(false);
    const fragment = document.createDocumentFragment();
    const template = element("file-row-template");
    let knownCount = 0;
    let knownBytes = 0;
    for (const file of files) {
        const row = template.content.firstElementChild.cloneNode(true);
        const download = row.querySelector(".file-download");
        const filename = typeof file.name === "string" ? file.name : "Unnamed file";
        const { category, splitBundle } = renderFileLabel(row, filename, file.mimeType);
        if (typeof file.relativePath === "string" && file.relativePath) {
            const path = row.querySelector(".file-path");
            path.textContent = file.relativePath;
            path.title = file.relativePath;
            path.hidden = false;
        }
        if (Number.isFinite(file.size) && file.size >= 0) {
            knownCount += 1;
            knownBytes += file.size;
        }
        row.querySelector(".file-size").textContent = `${fileSize(file.size)} · ${category}`;
        const viewOnce = file.viewOnce === true;
        row.querySelector(".file-install-hint").hidden = !splitBundle || viewOnce;
        const id = encodeURIComponent(file.id);
        download.hidden = viewOnce;
        if (viewOnce) {
            const badge = row.querySelector(".file-protection");
            badge.hidden = false;
            badge.textContent = file.viewState === "ready" ? "View-Once · Download Disabled"
                : file.viewState === "open" ? "View-Once · Opened" : "View-Once · No longer available";
        } else {
            download.href = downloadUrl(`/api/download/${id}`);
            download.setAttribute("aria-label", `Download ${filename}`);
            download.addEventListener("click", noteDownload);
        }
        const mime = typeof file.mimeType === "string" ? file.mimeType.toLowerCase().split(";", 1)[0].trim() : "";
        if (!viewOnce && mime.startsWith("image/")) {
            const badge = row.querySelector(".file-badge");
            const image = row.querySelector(".file-thumb");
            badge.textContent = "IMG";
            image.addEventListener("load", () => { badge.hidden = true; }, { once: true });
            image.addEventListener("error", () => { image.hidden = true; badge.hidden = false; }, { once: true });
            badge.hidden = true;
            image.hidden = false;
            image.src = downloadUrl(`/api/thumbnail/${id}`);
        }
        const kind = previewKind(mime);
        if (kind && (!viewOnce || file.viewState === "ready")) {
            const button = row.querySelector(".file-preview");
            row.classList.add("has-preview");
            button.hidden = false;
            button.dataset.fileId = file.id;
            button.textContent = viewOnce ? "Open once" : "Preview";
            button.setAttribute("aria-label", viewOnce ? `Open ${filename} once` : `Preview ${filename}`);
            button.addEventListener("click", () => showPreview(file.id, filename, kind, button, viewOnce));
        }
        fragment.append(row);
    }
    const list = element("files");
    list.textContent = "";
    list.append(fragment);
    list.hidden = files.length === 0;
    element("files-empty").hidden = files.length !== 0;
    const zipLink = element("download-all");
    zipLink.href = downloadUrl("/api/download-zip");
    zipLink.hidden = files.some((file) => file.viewOnce === true) || (files.length < 2 && !files.some((file) => file.relativePath));
    const summary = element("file-summary");
    const size = knownCount === files.length ? `${fileSize(knownBytes)} total`
        : knownCount ? `${fileSize(knownBytes)} known` : "Total size unavailable";
    summary.hidden = files.length === 0;
    summary.textContent = files.length ? `${files.length} ${files.length === 1 ? "file" : "files"} ready · ${size}` : "";
    if (previewRevoked && !element("workspace").hidden) element("files-title").focus({ preventScroll: true });
}

function previewKind(mime) {
    if (mime === "application/pdf") return "iframe";
    if (mime.startsWith("video/")) return "video";
    if (mime.startsWith("audio/")) return "audio";
    if (mime.startsWith("image/")) return "img";
    return null;
}

async function showPreview(id, filename, kind, trigger, viewOnce) {
    if (openPreview || element("workspace").hidden) return;
    const preview = { id, token, trigger, viewOnce, page: 0 };
    openPreview = preview;
    setText("preview-title", filename);
    element("preview-title").title = filename;
    element("preview-protection").hidden = !viewOnce;
    previewDialog.dataset.protected = String(viewOnce);
    setFeedback("preview-feedback", viewOnce ? "Opening your one-time view…" : "");
    const pathId = encodeURIComponent(id);
    previewDownload.hidden = viewOnce;
    if (!viewOnce) {
        previewDownload.href = downloadUrl(`/api/download/${pathId}`);
        previewDownload.setAttribute("aria-label", `Download ${filename}`);
    }
    if (nativeDialog) previewDialog.showModal();
    else {
        previewDialog.setAttribute("open", "");
        previewDialog.classList.add("fallback-preview");
        previewDialog.setAttribute("role", "dialog");
        previewDialog.setAttribute("aria-modal", "true");
        element("workspace").inert = true;
    }
    closePreviewButton.focus({ preventScroll: true });

    if (viewOnce) {
        try {
            const { response, data } = await request(`/api/view-once/${pathId}/open`, { body: {}, authenticated: true, auth: preview.token });
            if (typeof data?.view === "string") preview.key = data.view;
            if (openPreview !== preview) return releaseView(preview);
            if (response.status === 401) return requirePairing("Enter the current 4-digit PIN to unlock.");
            if (!response.ok || !preview.key) {
                setFeedback("preview-feedback", "This one-time view is already open or no longer available.", true);
                syncWhenVisible();
                return;
            }
            preview.heartbeat = setInterval(() => keepViewOpen(preview), 15000);
            setFeedback("preview-feedback", "");
        } catch (_) {
            if (openPreview === preview) setFeedback("preview-feedback", "Couldn’t open the one-time view.", true);
            return;
        }
        if (kind === "iframe") return loadProtectedPage(preview, 0);
    }
    const media = document.createElement(kind);
    if (kind === "img") {
        media.alt = filename;
        if (viewOnce) media.draggable = false;
    }
    if (kind === "video" || kind === "audio") {
        media.controls = true;
        media.preload = "metadata";
        media.setAttribute("aria-label", filename);
        if (kind === "video") media.setAttribute("playsinline", "");
        if (viewOnce) restrictPlayback(media);
    }
    if (kind === "iframe") {
        media.title = `PDF preview: ${filename}`;
        media.referrerPolicy = "no-referrer";
    }
    if (kind === "iframe" && navigator.pdfViewerEnabled === false) {
        setFeedback("preview-feedback", "This browser can’t show PDFs here. Download the file to open it.");
    } else {
        media.addEventListener("error", () => {
            if (openPreview !== preview) return;
            setFeedback("preview-feedback", viewOnce ? "This file couldn’t be previewed here." : "This file couldn’t be previewed. Try Download instead.", true);
            syncWhenVisible();
        });
        media.src = previewUrl(preview);
        previewStage.append(media);
    }
}

function previewUrl(preview, page = null) {
    const query = new URLSearchParams();
    if (preview.token) query.set("token", preview.token);
    if (preview.key) query.set("view", preview.key);
    if (page !== null) query.set("page", String(page));
    const params = query.toString();
    return `/api/preview/${encodeURIComponent(preview.id)}${params ? `?${params}` : ""}`;
}

function restrictPlayback(media) {
    media.setAttribute("controlslist", "nodownload noremoteplayback nofullscreen");
    media.disablePictureInPicture = true;
    media.disableRemotePlayback = true;
}

async function keepViewOpen(preview) {
    if (document.hidden || openPreview !== preview) return;
    try {
        const { response } = await request(`/api/view-once/${encodeURIComponent(preview.id)}/renew`, {
            body: { view: preview.key }, authenticated: true, auth: preview.token,
        });
        if (openPreview !== preview) return;
        if (response.status === 401) requirePairing("Enter the current 4-digit PIN to unlock.");
        else if (!response.ok) closePreview();
    } catch (_) { /* An abandoned view expires without a close request. */ }
}

function releaseView(preview) {
    if (!preview.key) return;
    const view = preview.key;
    preview.key = null;
    request(`/api/view-once/${encodeURIComponent(preview.id)}/close`, {
        body: { view }, authenticated: true, auth: preview.token, keepalive: true,
    }).catch(() => {}).finally(syncWhenVisible);
}

async function loadProtectedPage(preview, page) {
    if (openPreview !== preview || preview.pageRequest) return;
    const controller = new AbortController();
    preview.pageRequest = controller;
    const timeout = setTimeout(() => controller.abort(), 12000);
    pageBack.disabled = pageForward.disabled = true;
    setFeedback("preview-feedback", "Opening page…");
    try {
        const response = await fetch(previewUrl(preview, page), { cache: "no-store", credentials: "omit", signal: controller.signal });
        if (openPreview !== preview) return;
        if (response.status === 401) return requirePairing("Enter the current 4-digit PIN to unlock.");
        const count = Number(response.headers.get("X-ShareLy-Page-Count"));
        if (!response.ok || !Number.isSafeInteger(count) || count <= page) throw new Error("Page unavailable");
        const jpeg = await response.blob();
        if (openPreview !== preview) return;
        const image = document.createElement("img");
        image.draggable = false;
        image.alt = `Page ${page + 1} of ${count}`;
        if (preview.pageUrl) URL.revokeObjectURL(preview.pageUrl);
        image.src = preview.pageUrl = URL.createObjectURL(jpeg);
        previewStage.replaceChildren(image);
        preview.page = page;
        preview.pageCount = count;
        setText("preview-page", image.alt);
        element("preview-pages").hidden = false;
        setFeedback("preview-feedback", "");
    } catch (_) {
        if (openPreview === preview) setFeedback("preview-feedback", "This page couldn’t be previewed here.", true);
    } finally {
        clearTimeout(timeout);
        preview.pageRequest = null;
        if (openPreview === preview) {
            pageBack.disabled = preview.page <= 0;
            pageForward.disabled = preview.page + 1 >= (preview.pageCount || 1);
        }
    }
}

function clearMedia(media) {
    if (!media) return;
    media.pause?.();
    media.removeAttribute("src");
    media.load?.();
}

function closePreview(restoreFocus = true) {
    const previous = openPreview;
    if (!previous) return;
    openPreview = null;
    clearInterval(previous.heartbeat);
    previous.pageRequest?.abort();
    if (previous.pageUrl) URL.revokeObjectURL(previous.pageUrl);
    releaseView(previous);
    clearMedia(previewStage.firstElementChild);
    previewStage.replaceChildren();
    element("preview-pages").hidden = true;
    previewDownload.removeAttribute("href");
    if (nativeDialog) previewDialog.close();
    else {
        previewDialog.removeAttribute("open");
        element("workspace").inert = false;
    }
    if (restoreFocus && !element("workspace").hidden) {
        const trigger = previous.trigger.isConnected ? previous.trigger : Array.from(document.querySelectorAll(".file-preview"))
            .find((button) => button.dataset.fileId === previous.id);
        (trigger || element("files-title")).focus({ preventScroll: true });
    }
}

previewDownload.addEventListener("click", noteDownload);
closePreviewButton.addEventListener("click", () => closePreview());
pageBack.addEventListener("click", () => { if (openPreview && openPreview.page > 0) loadProtectedPage(openPreview, openPreview.page - 1); });
pageForward.addEventListener("click", () => {
    if (openPreview && openPreview.page + 1 < openPreview.pageCount) loadProtectedPage(openPreview, openPreview.page + 1);
});
for (const type of ["contextmenu", "dragstart"]) {
    previewDialog.addEventListener(type, (event) => { if (openPreview?.viewOnce) event.preventDefault(); });
}
previewDialog.addEventListener("cancel", (event) => { event.preventDefault(); closePreview(); });
previewDialog.addEventListener("click", (event) => {
    if (event.target !== previewDialog) return;
    const bounds = previewDialog.getBoundingClientRect();
    if (event.clientX < bounds.left || event.clientX > bounds.right || event.clientY < bounds.top || event.clientY > bounds.bottom) closePreview();
});
document.addEventListener("keydown", (event) => {
    if (nativeDialog || !openPreview) return;
    if (event.key === "Escape") closePreview();
    if (event.key !== "Tab") return;
    const stops = Array.from(previewDialog.querySelectorAll("button:not(:disabled), a[href], audio[controls], video[controls]"))
        .filter((control) => !control.closest("[hidden]"));
    const first = stops[0] || closePreviewButton;
    const last = stops[stops.length - 1] || first;
    if (!previewDialog.contains(document.activeElement) || document.activeElement === (event.shiftKey ? first : last)) {
        event.preventDefault();
        (event.shiftKey ? last : first).focus();
    }
});
window.addEventListener("pagehide", () => {
    closePreview(false);
    if (uploadRequest && !uploadRequest.signal.aborted) {
        // End the worker or request without discarding the checkpoint for a return to this tab.
        uploadRequest.paused = true;
        uploadRequest.abort();
    }
});

function noteDownload() {
    // Let the browser save the streamed attachment directly; there is no XHR/Blob to hold in memory.
    downloadWakeUntil = Date.now() + DOWNLOAD_GRACE_MS;
    clearTimeout(downloadWakeTimer);
    downloadWakeTimer = setTimeout(updateScreenWake, DOWNLOAD_GRACE_MS);
    clearTimeout(downloadToastTimer);
    setText("download-feedback", "Download requested. Check your browser’s downloads.");
    downloadToastTimer = setTimeout(() => setText("download-feedback", ""), 4200);
    updateScreenWake();
}
element("download-all").addEventListener("click", noteDownload);

function resetDownloadWake() {
    activeDownloads = 0;
    downloadWakeUntil = 0;
    clearTimeout(downloadWakeTimer);
    clearTimeout(downloadToastTimer);
    setText("download-feedback", "");
    updateScreenWake();
}

function needsWakeLock() {
    return !document.hidden && Boolean(uploadRequest || (downloadWakeUntil && (activeDownloads || Date.now() < downloadWakeUntil)));
}

async function updateScreenWake() {
    if (!needsWakeLock()) {
        const lock = screenLock;
        screenLock = null;
        if (lock && !lock.released) {
            try { await lock.release(); } catch (_) { /* Best effort. */ }
        }
        return;
    }
    if (screenLock || requestingWakeLock || !navigator.wakeLock?.request) return;
    requestingWakeLock = true;
    try {
        const lock = await navigator.wakeLock.request("screen");
        if (!needsWakeLock()) {
            await lock.release();
            return;
        }
        screenLock = lock;
        lock.addEventListener("release", () => { if (screenLock === lock) screenLock = null; });
    } catch (_) { /* Not available on plain LAN HTTP or when the browser denies it. */ }
    finally { requestingWakeLock = false; }
}

function timeLeft(seconds) {
    if (seconds >= 3600) return `${Math.floor(seconds / 3600)}h ${Math.floor(seconds / 60) % 60}m left`;
    if (seconds >= 60) return `${Math.floor(seconds / 60)}m ${seconds % 60}s left`;
    return `${seconds}s left`;
}

function renderUploadProgress(loaded, total, bytesPerSecond, saving = false, phase = saving ? "SAVING" : "UPLOADING") {
    const percent = saving ? 100 : total > 0 ? Math.min(100, Math.floor(100 * loaded / total)) : null;
    const meter = element("upload-meter");
    meter.dataset.indeterminate = String(percent === null);
    if (percent === null) meter.removeAttribute("aria-valuenow");
    else meter.setAttribute("aria-valuenow", String(percent));
    element("upload-ring-arc").setAttribute("stroke-dashoffset", String(RING_LENGTH * (1 - (percent ?? 0) / 100)));
    setText("upload-percent", percent === null ? "—" : `${percent}%`);
    setText("upload-phase", phase);
    element("upload-phase").dataset.saving = String(saving);

    const mbps = bytesPerSecond / 1000000;
    setText("upload-speed", mbps > 0 && !saving ? `${mbps < .01 ? "<0.01" : decimals.format(mbps)} MB/s` : "— MB/s");
    const stats = `${fileSize(loaded)} / ${total === null ? "—" : fileSize(total)}`;
    const eta = !saving && bytesPerSecond > 0 && total > loaded ? timeLeft(Math.ceil((total - loaded) / bytesPerSecond)) : "";
    setText("upload-stats", eta ? `${stats} · ${eta}` : stats);
}

const fileCount = (count) => `${count} ${count === 1 ? "file" : "files"}`;
const totalSize = (files) => files.reduce((sum, file) => sum + file.size, 0);

function uploadRow(file) {
    const row = element("upload-row-template").content.firstElementChild.cloneNode(true);
    renderFileLabel(row, file.name, file.type);
    row.querySelector(".file-size").textContent = fileSize(file.size);
    return row;
}

function renderSelectedFiles() {
    element("resume-upload-hint").hidden = !savedUpload || selectedFiles.length > 0 || Boolean(uploadRequest);
    const selection = element("upload-selection");
    selection.hidden = !selectedFiles.length || Boolean(uploadRequest);
    if (uploadRequest) return;

    const list = element("selected-files");
    const previousScroll = list.scrollTop;
    const fragment = document.createDocumentFragment();
    selectedFiles.forEach((file, index) => {
        const row = uploadRow(file);
        const remove = row.querySelector(".transfer-remove");
        remove.hidden = false;
        remove.setAttribute("aria-label", `Remove ${file.name}`);
        remove.addEventListener("click", () => {
            const moveFocus = document.activeElement === remove;
            selectedFiles.splice(index, 1);
            setFeedback("upload-feedback", "");
            renderSelectedFiles();
            if (moveFocus) {
                const next = list.querySelectorAll(".transfer-remove")[Math.min(index, selectedFiles.length - 1)];
                (next || chooseFiles).focus({ preventScroll: true });
            }
        });
        fragment.append(row);
    });
    list.replaceChildren(fragment);
    list.scrollTop = previousScroll;
    confirmUpload.textContent = `Confirm & Send (${fileCount(selectedFiles.length)} · ${fileSize(totalSize(selectedFiles))})`;
}

function queueSelection(files) {
    if (!files.length || uploadRequest || element("workspace").hidden) return;
    const next = selectedFiles.concat(files);
    if (next.length > MAX_UPLOAD_FILES || totalSize(next) > MAX_UPLOAD_BYTES) {
        setFeedback("upload-feedback", UPLOAD_LIMIT, true);
        return;
    }
    selectedFiles = next;
    setFeedback("upload-feedback", "");
    renderSelectedFiles();
}

function recordSessionDelivery(files) {
    const time = new Date();
    for (const file of files) sessionSentFiles.push({ name: file.name, size: file.size, time, status: "Delivered" });

    const list = element("session-sent-files");
    const fragment = document.createDocumentFragment();
    for (const file of sessionSentFiles.slice().reverse()) {
        const row = uploadRow(file);
        const timeLabel = row.querySelector(".sent-time");
        timeLabel.dateTime = file.time.toISOString();
        timeLabel.textContent = sentTime.format(file.time);
        timeLabel.hidden = false;
        const badge = row.querySelector(".delivered-badge");
        badge.textContent = file.status;
        badge.hidden = false;
        fragment.append(row);
    }
    list.replaceChildren(fragment);
    list.scrollTop = 0;
    element("sent-session").hidden = false;
}

function dismissUploadProgress() {
    const moveFocus = document.activeElement === cancelUpload && !element("workspace").hidden;
    cancelUpload.disabled = true;
    if (moveFocus) (selectedFiles.length ? confirmUpload : chooseFiles).focus({ preventScroll: true });
    if (matchMedia("(prefers-reduced-motion: reduce)").matches) {
        uploadProgress.hidden = true;
        return;
    }
    uploadProgress.dataset.closing = "true";
    uploadHideTimer = setTimeout(() => { uploadProgress.hidden = true; }, 140);
}

function readSavedUpload() {
    try {
        const value = JSON.parse(sessionStorage.getItem(UPLOAD_SESSION_KEY));
        if (/^[\da-f-]{36}$/.test(value?.id) && /^[\da-f]{64}$/.test(value?.identity)) return value;
    } catch (_) { /* Reload resume is unavailable if storage is disabled. */ }
    return null;
}

function saveUpload(value) {
    savedUpload = value;
    try {
        if (value) sessionStorage.setItem(UPLOAD_SESSION_KEY, JSON.stringify(value));
        else sessionStorage.removeItem(UPLOAD_SESSION_KEY);
    } catch (_) { /* The current tab can still retry without storage. */ }
}

function newUploadId() {
    const bytes = crypto.getRandomValues(new Uint8Array(16));
    bytes[6] = (bytes[6] & 15) | 64;
    bytes[8] = (bytes[8] & 63) | 128;
    const hex = Array.from(bytes, (value) => value.toString(16).padStart(2, "0")).join("");
    return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

function uploadHeaders(id, auth) {
    const headers = { "X-File-Id": id };
    if (auth) headers["X-Auth-Token"] = auth;
    if (tabId) headers["X-SmartShare-Tab"] = tabId;
    return headers;
}

function discardSavedUpload(auth) {
    const previous = savedUpload;
    saveUpload(null);
    if (previous) fetch("/api/upload/discard", {
        method: "POST", headers: uploadHeaders(previous.id, auth), credentials: "omit", redirect: "error", keepalive: true,
    }).catch(() => {});
}

function hashUpload(files, signal) {
    return new Promise((resolve, reject) => {
        if (signal.aborted) return reject(new Error("File check canceled"));
        const worker = new Worker("/upload-hash.js");
        const finish = (result) => {
            worker.terminate();
            signal.removeEventListener("abort", abort);
            if (result) resolve(result); else reject(new Error("Could not read selected files"));
        };
        const abort = () => finish(null);
        signal.addEventListener("abort", abort, { once: true });
        worker.onmessage = ({ data }) => finish(data);
        worker.onerror = worker.onmessageerror = abort;
        try { worker.postMessage(files); } catch (_) { abort(); }
    });
}

async function uploadCheckpoint(task, manifest) {
    const controller = new AbortController();
    const abort = () => controller.abort();
    const timeout = setTimeout(abort, 8000);
    task.signal.addEventListener("abort", abort, { once: true });
    try {
        const response = await fetch("/api/upload/checkpoint", {
            method: "POST", headers: { ...uploadHeaders(task.id, task.auth), "Content-Type": "application/json" },
            body: JSON.stringify(manifest), credentials: "omit", redirect: "error", signal: controller.signal,
        });
        return { status: response.status, data: response.ok ? await response.json() : null };
    } catch (_) { return { status: 0 }; }
    finally {
        clearTimeout(timeout);
        task.signal.removeEventListener("abort", abort);
    }
}

function sendUploadSuffix(task, batch, offsets, total) {
    return new Promise((resolve) => {
        const body = new Blob(batch.map((file, i) => file.slice(offsets[i])), { type: "application/octet-stream" });
        const already = offsets.reduce((sum, offset) => sum + offset, 0);
        renderUploadProgress(already, total, 0);
        setFeedback("upload-feedback", already ? `Continuing from ${fileSize(already)}…` : "Sending files to your phone…");
        const xhr = new XMLHttpRequest();
        xhr.open("POST", "/api/upload");
        xhr.responseType = "json";
        for (const [name, value] of Object.entries(uploadHeaders(task.id, task.auth))) xhr.setRequestHeader(name, value);
        xhr.setRequestHeader("Content-Type", "application/octet-stream");
        xhr.setRequestHeader("X-Resume-Offset", String(already));
        let timer;
        let sampleTime = performance.now();
        let sampleLoaded = 0;
        let speed = 0;
        const abort = () => xhr.abort();
        const deadline = (ms) => { clearTimeout(timer); timer = setTimeout(abort, ms); };
        const finish = (status, data) => {
            clearTimeout(timer);
            task.signal.removeEventListener("abort", abort);
            resolve({ status, data });
        };
        xhr.upload.onprogress = (event) => {
            deadline(75_000);
            const now = performance.now();
            if (now - sampleTime >= 200) {
                const rate = 1000 * Math.max(0, event.loaded - sampleLoaded) / (now - sampleTime);
                speed = speed ? .65 * speed + .35 * rate : rate;
                sampleTime = now;
                sampleLoaded = event.loaded;
            }
            renderUploadProgress(Math.min(total, already + event.loaded), total, speed);
        };
        xhr.upload.onload = () => {
            deadline(240_000);
            renderUploadProgress(total, total, 0, true);
            setFeedback("upload-feedback", "Finishing on your phone…");
        };
        xhr.onload = () => finish(xhr.status, xhr.response);
        xhr.onerror = xhr.onabort = () => finish(0);
        task.signal.addEventListener("abort", abort, { once: true });
        deadline(body.size ? 75_000 : 240_000);
        try { xhr.send(body); } catch (_) { finish(0); }
    });
}

function retryDelay(ms, signal) {
    return new Promise((resolve) => {
        const finish = () => { clearTimeout(wait); signal.removeEventListener("abort", finish); resolve(); };
        const wait = setTimeout(finish, ms);
        signal.addEventListener("abort", finish, { once: true });
    });
}

async function runUpload(task, files, total) {
    const { entries, identity } = await hashUpload(files, task.signal);
    if (task.signal.aborted) return { status: 0 };
    if (savedUpload?.identity !== identity) {
        discardSavedUpload(task.auth);
        saveUpload({ identity, id: newUploadId() });
    }
    task.id = savedUpload.id;
    const batch = entries.map(({ index }) => files[index]);
    const manifest = { files: entries.map(({ header }) => header) };
    let result;
    // A dropped connection can keep the phone's upload slot until its 45-second timeout.
    for (const wait of [0, 1500, 4000, 9000, 32_000]) {
        if (wait) {
            renderUploadProgress(0, null, 0, false, "RECONNECTING");
            setFeedback("upload-feedback", "Connection interrupted. Trying to continue…");
            await retryDelay(wait, task.signal);
        }
        if (task.signal.aborted) return { status: 0 };
        result = await uploadCheckpoint(task, manifest);
        if (task.signal.aborted) return { status: 0 };
        if (result.status === 200) {
            if (result.data?.receipt) return { status: 201, data: result.data.receipt };
            const offsets = result.data?.offsets;
            if (!Array.isArray(offsets) || offsets.length !== batch.length ||
                !offsets.every((offset, i) => Number.isSafeInteger(offset) && offset >= 0 && offset <= batch[i].size)) return { status: 400 };
            result = await sendUploadSuffix(task, batch, offsets, total);
        }
        if (![0, 408, 409, 503].includes(result.status) || task.signal.aborted) return result;
    }
    return result;
}

async function startUpload(files) {
    if (!files.length || uploadRequest || element("workspace").hidden) return;
    const payloadBytes = totalSize(files);
    if (files.length > MAX_UPLOAD_FILES || payloadBytes > MAX_UPLOAD_BYTES) {
        setFeedback("upload-feedback", UPLOAD_LIMIT, true);
        return;
    }
    const controller = new AbortController();
    const task = { signal: controller.signal, auth: token, abort: () => controller.abort() };
    const revision = accessRevision;
    const moveFocus = document.activeElement === confirmUpload;
    uploadRequest = task;
    renderSelectedFiles();
    clearDropHighlight();
    chooseFiles.disabled = true;
    cancelUpload.disabled = false;
    clearTimeout(uploadHideTimer);
    delete uploadProgress.dataset.closing;
    const filename = files[0].name;
    setText("upload-name", filename);
    element("upload-name").title = filename;
    const more = element("upload-more");
    more.hidden = files.length === 1;
    more.textContent = files.length > 1 ? `+${files.length - 1} more` : "";
    renderUploadProgress(0, null, 0, false, "PREPARING");
    uploadProgress.hidden = false;
    if (moveFocus) cancelUpload.focus({ preventScroll: true });
    setFeedback("upload-feedback", "Checking the selected files…");
    updateScreenWake();
    let status, data;
    try { ({ status, data } = await runUpload(task, files, payloadBytes)); }
    catch (_) { status = 400; }
    uploadRequest = null;
    chooseFiles.disabled = false;
    let message;
    let error = true;
    if (task.signal.aborted) {
        if (task.canceled) message = "Upload canceled.";
        else if (task.paused) message = "Upload paused. Confirm & Send again to continue.";
        else message = "Pair again and confirm to send.";
    } else if (status === 201 && data?.count === files.length) {
        saveUpload(null);
        recordSessionDelivery(files);
        selectedFiles = [];
        error = false;
        const count = data.count;
        const pending = Number(data.pendingCount) || 0;
        message = pending === count ? `${fileCount(count)} delivered for review on your phone. Not saved to Downloads yet.`
            : pending ? `${fileCount(count - pending)} saved in Downloads/ShareLy. ${fileCount(pending)} ready to review.`
            : `${fileCount(count)} saved in Downloads/ShareLy.`;
    } else {
        const errors = {
            0: "Connection lost. Confirm & Send again to continue when you’re connected.",
            401: "Pair again and confirm to send.",
            403: "The phone can’t save uploads. On Android 7–9, go to Settings → Storage & Organization and tap Allow saving uploads.",
            408: "Connection interrupted. Confirm & Send again to continue.",
            409: "The upload couldn’t continue yet. Wait a moment and try again, or clear the selection to start over.",
            413: UPLOAD_LIMIT,
            422: "The files didn’t match. Choose them again and retry.",
            503: "Another upload is in progress. Try again when it finishes.",
            507: "The phone couldn’t save the files. Check its available storage.",
        };
        message = errors[status] || "Couldn’t upload. Check your selection and try again.";
    }
    renderSelectedFiles();
    dismissUploadProgress();
    setFeedback("upload-feedback", message, error);
    updateScreenWake();
    if (status === 401 && revision === accessRevision) requirePairing("Enter the current PIN, then confirm to send.");
}

chooseFiles.addEventListener("click", () => filePicker.click());
filePicker.addEventListener("change", () => {
    queueSelection(Array.from(filePicker.files || []));
    filePicker.value = "";
});
confirmUpload.addEventListener("click", () => startUpload(selectedFiles.slice()));
element("clear-selection").addEventListener("click", () => {
    discardSavedUpload(token);
    selectedFiles = [];
    renderSelectedFiles();
    setFeedback("upload-feedback", "");
    chooseFiles.focus({ preventScroll: true });
});
cancelUpload.addEventListener("click", () => {
    if (!uploadRequest) return;
    uploadRequest.canceled = true;
    uploadRequest.abort();
    discardSavedUpload(uploadRequest.auth);
});

const draggingFiles = (event) => Boolean(event.dataTransfer?.files?.length) || Array.from(event.dataTransfer?.types || []).includes("Files");
let dragDepth = 0;
function clearDropHighlight() {
    dragDepth = 0;
    delete dropZone.dataset.dragging;
}
dropZone.addEventListener("dragenter", (event) => {
    if (draggingFiles(event) && !uploadRequest) {
        event.preventDefault();
        dragDepth += 1;
        dropZone.dataset.dragging = "true";
    }
});
dropZone.addEventListener("dragleave", () => {
    dragDepth = Math.max(0, dragDepth - 1);
    if (!dragDepth) clearDropHighlight();
});
dropZone.addEventListener("dragover", (event) => {
    if (draggingFiles(event)) {
        event.preventDefault();
        event.dataTransfer.dropEffect = uploadRequest ? "none" : "copy";
    }
});
dropZone.addEventListener("drop", (event) => {
    if (!draggingFiles(event)) return;
    event.preventDefault();
    clearDropHighlight();
    queueSelection(Array.from(event.dataTransfer?.files || []));
});
document.addEventListener("dragover", (event) => { if (draggingFiles(event)) event.preventDefault(); });
document.addEventListener("drop", (event) => {
    if (!draggingFiles(event)) return;
    event.preventDefault();
    clearDropHighlight();
});

async function copyText(text) {
    if (navigator.clipboard?.writeText) {
        try { await navigator.clipboard.writeText(text); return true; } catch (_) { /* Plain LAN HTTP uses the fallback. */ }
    }
    const previousFocus = document.activeElement;
    const buffer = document.createElement("textarea");
    buffer.className = "copy-buffer";
    buffer.readOnly = true;
    buffer.value = text;
    document.body.append(buffer);
    try {
        buffer.focus({ preventScroll: true });
        buffer.select();
        buffer.setSelectionRange(0, text.length);
        return document.execCommand("copy");
    } catch (_) {
        return false;
    } finally {
        buffer.remove();
        previousFocus?.focus({ preventScroll: true });
    }
}

element("copy").addEventListener("click", async () => {
    if (!incoming.textContent) return;
    const feedback = element("copy-feedback");
    if (await copyText(incoming.textContent)) {
        feedback.textContent = "Copied.";
    } else {
        const range = document.createRange();
        range.selectNodeContents(incoming);
        const selection = window.getSelection();
        selection?.removeAllRanges();
        selection?.addRange(range);
        feedback.textContent = "Use your browser’s Copy command for the selected text.";
    }
});

element("retry").addEventListener("click", sync);
function syncWhenVisible() { if (!document.hidden && !pairing && !sending) sync(); }
function refreshPolling() {
    clearInterval(syncTimer);
    if (!document.hidden) {
        syncWhenVisible();
        syncTimer = setInterval(syncWhenVisible, 2000);
    }
    updateScreenWake();
}
document.addEventListener("visibilitychange", refreshPolling);
window.addEventListener("pageshow", (event) => { if (event.persisted) refreshPolling(); });
renderSelectedFiles();
refreshPolling();
