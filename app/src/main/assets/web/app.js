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
const number = new Intl.NumberFormat(undefined, { maximumFractionDigits: 1 });
const decimals = new Intl.NumberFormat(undefined, { maximumFractionDigits: 2 });
const sentTime = new Intl.DateTimeFormat(undefined, { hour: "numeric", minute: "2-digit" });
const SESSION_TOKEN_KEY = "smartshare_token";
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
let uploadHideTimer;
let activeDownloads = 0;
let downloadWakeUntil = 0;
let downloadWakeTimer;
let downloadToastTimer;
let screenLock = null;
let requestingWakeLock = false;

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

async function request(path, { body, authenticated = false, storeAttachmentCookies = false } = {}) {
    const headers = { Accept: "application/json" };
    if (body !== undefined) headers["Content-Type"] = "application/json";
    if (authenticated && token) headers["X-Auth-Token"] = token;
    if (tabId && path === "/api/files") headers["X-SmartShare-Tab"] = tabId;
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 4500);
    try {
        const response = await fetch(path, {
            method: body === undefined ? "GET" : "POST",
            headers, body: body === undefined ? undefined : JSON.stringify(body),
            cache: "no-store", credentials: storeAttachmentCookies ? "same-origin" : "omit",
            redirect: "error", signal: controller.signal,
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
    uploadRequest?.abort();
    resetDownloadWake();
    if (wasHidden) pinInput.focus({ preventScroll: true });
}

function showOffline() {
    const wasPairing = !pinDialog.hidden;
    renderIncoming("");
    renderFiles([]);
    resetDownloadWake();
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
    const [clipboard, files] = await Promise.all([
        request("/api/clipboard", { authenticated: true }),
        request("/api/files", { authenticated: true }),
    ]);
    if (document.hidden || revision !== accessRevision) return;
    if (clipboard.response.status === 401 || files.response.status === 401) {
        requirePairing("Enter the current 4-digit PIN to unlock.");
        return;
    }
    if (!clipboard.response.ok || !files.response.ok || typeof clipboard.data?.text !== "string" || !Array.isArray(files.data)) {
        throw new Error("Workspace unavailable");
    }
    renderIncoming(clipboard.data.text, clipboard.data.timestamp);
    renderFiles(files.data);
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
    row.querySelector(".file-name").textContent = filename;
    return { category, splitBundle };
}

function renderFiles(files) {
    const latest = JSON.stringify({ files, token });
    if (fileVersion === latest) return;
    fileVersion = latest;
    const fragment = document.createDocumentFragment();
    const template = element("file-row-template");
    let knownCount = 0;
    let knownBytes = 0;
    for (const file of files) {
        const row = template.content.firstElementChild.cloneNode(true);
        const download = row.querySelector("a");
        const filename = typeof file.name === "string" ? file.name : "Unnamed file";
        const { category, splitBundle } = renderFileLabel(row, filename, file.mimeType);
        if (Number.isFinite(file.size) && file.size >= 0) {
            knownCount += 1;
            knownBytes += file.size;
        }
        row.querySelector(".file-size").textContent = `${fileSize(file.size)} · ${category}`;
        row.querySelector(".file-install-hint").hidden = !splitBundle;
        download.href = downloadUrl(`/api/download/${encodeURIComponent(file.id)}`);
        download.setAttribute("aria-label", `Download ${filename}`);
        download.addEventListener("click", noteDownload);
        fragment.append(row);
    }
    const list = element("files");
    list.textContent = "";
    list.append(fragment);
    list.hidden = files.length === 0;
    element("files-empty").hidden = files.length !== 0;
    const zipLink = element("download-all");
    zipLink.href = downloadUrl("/api/download-zip");
    zipLink.hidden = files.length < 2;
    const summary = element("file-summary");
    const size = knownCount === files.length ? `${fileSize(knownBytes)} total`
        : knownCount ? `${fileSize(knownBytes)} known` : "Total size unavailable";
    summary.hidden = files.length === 0;
    summary.textContent = files.length ? `${files.length} ${files.length === 1 ? "file" : "files"} ready · ${size}` : "";
}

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

function renderUploadProgress(loaded, total, bytesPerSecond, saving = false) {
    const percent = saving ? 100 : total > 0 ? Math.min(100, Math.floor(100 * loaded / total)) : null;
    const meter = element("upload-meter");
    meter.dataset.indeterminate = String(percent === null);
    if (percent === null) meter.removeAttribute("aria-valuenow");
    else meter.setAttribute("aria-valuenow", String(percent));
    element("upload-ring-arc").setAttribute("stroke-dashoffset", String(RING_LENGTH * (1 - (percent ?? 0) / 100)));
    setText("upload-percent", percent === null ? "—" : `${percent}%`);
    setText("upload-phase", saving ? "SAVING" : "UPLOADING");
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

function startUpload(files) {
    if (!files.length || uploadRequest || element("workspace").hidden) return;
    const payloadBytes = totalSize(files);
    if (files.length > MAX_UPLOAD_FILES || payloadBytes > MAX_UPLOAD_BYTES) {
        setFeedback("upload-feedback", UPLOAD_LIMIT, true);
        return;
    }

    const form = new FormData();
    for (const file of files) form.append("files", file);
    const xhr = new XMLHttpRequest();
    xhr.open("POST", "/api/upload");
    xhr.responseType = "json";
    if (token) xhr.setRequestHeader("X-Auth-Token", token);
    if (tabId) xhr.setRequestHeader("X-SmartShare-Tab", tabId);
    const revision = accessRevision;

    let sampleTime = performance.now();
    let sampleLoaded = 0;
    let bytesPerSecond = 0;
    let currentLoaded = 0;
    // XHR reports bytes for the whole multipart request, not the current file.
    xhr.upload.onprogress = (event) => {
        if (uploadRequest !== xhr) return;
        const currentTotal = event.lengthComputable ? event.total : null;
        currentLoaded = currentTotal === null ? event.loaded : Math.min(event.loaded, currentTotal);
        const now = performance.now();
        if (now > sampleTime && (now - sampleTime >= 200 || currentLoaded === currentTotal)) {
            const rate = 1000 * Math.max(0, currentLoaded - sampleLoaded) / (now - sampleTime);
            bytesPerSecond = bytesPerSecond ? .65 * rate + .35 * bytesPerSecond : rate;
            sampleTime = now;
            sampleLoaded = currentLoaded;
        }
        renderUploadProgress(currentLoaded, currentTotal, bytesPerSecond);
    };
    xhr.upload.onload = (event) => {
        if (uploadRequest !== xhr) return;
        const size = event.lengthComputable ? event.total : event.loaded || currentLoaded || payloadBytes;
        renderUploadProgress(size, size, 0, true);
        setFeedback("upload-feedback", "Finishing on your phone…");
    };

    function finishUpload(message, error) {
        if (uploadRequest !== xhr) return;
        uploadRequest = null;
        chooseFiles.disabled = false;
        renderSelectedFiles();
        dismissUploadProgress();
        setFeedback("upload-feedback", message, error);
        updateScreenWake();
    }

    xhr.onload = () => {
        if (uploadRequest !== xhr) return;
        if (xhr.status === 201) {
            const count = Number(xhr.response?.count) || files.length;
            recordSessionDelivery(files);
            selectedFiles = [];
            finishUpload(xhr.response?.pendingReview
                ? `${fileCount(count)} delivered to your phone for review. Not saved to Downloads yet.`
                : `${fileCount(count)} saved in Downloads/ShareLy.`, false);
        } else if (xhr.status === 401) {
            finishUpload("Pair again and retry the upload.", true);
            if (revision === accessRevision) requirePairing("Enter the current PIN, then confirm to retry your upload.");
        } else {
            const errors = {
                400: "Couldn’t read the upload. Check your selection and try again.",
                403: "The phone can’t save uploads. On Android 7–9, go to ShareLy → Settings → Transfers and tap Allow saving uploads.",
                413: UPLOAD_LIMIT,
                503: "Another upload is in progress. Try again when it finishes.",
                507: "The phone couldn’t save the files. Check its available storage.",
            };
            finishUpload(errors[xhr.status] || "Couldn’t upload. Check your selection and try again.", true);
        }
    };
    xhr.onerror = () => finishUpload("Connection lost during upload. Check your connection and try again.", true);
    xhr.onabort = () => finishUpload("Upload canceled in this browser.", true);

    const moveFocus = document.activeElement === confirmUpload;
    uploadRequest = xhr;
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
    renderUploadProgress(0, payloadBytes, 0);
    uploadProgress.hidden = false;
    if (moveFocus) cancelUpload.focus({ preventScroll: true });
    setFeedback("upload-feedback", "Sending files to your phone…");
    updateScreenWake();
    try { xhr.send(form); }
    catch (_) { finishUpload("Couldn’t start the upload. Try again.", true); }
}

chooseFiles.addEventListener("click", () => filePicker.click());
filePicker.addEventListener("change", () => {
    queueSelection(Array.from(filePicker.files || []));
    filePicker.value = "";
});
confirmUpload.addEventListener("click", () => startUpload(selectedFiles.slice()));
element("clear-selection").addEventListener("click", () => {
    selectedFiles = [];
    renderSelectedFiles();
    setFeedback("upload-feedback", "");
    chooseFiles.focus({ preventScroll: true });
});
cancelUpload.addEventListener("click", () => uploadRequest?.abort());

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
refreshPolling();
