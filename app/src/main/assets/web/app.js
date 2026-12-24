import {
  applyWsEvent,
  computeFastFileSha256,
  directionText,
  extractTokenFromSearch,
  formatBytes,
  formatSpeed,
  makeTransferId,
  statusText,
} from "./helpers.js";
import { RemoteClient } from "./remote.js";
import {
  detectInitialMode,
  extractRoomFromSearch,
  filterSafeHttpUrls,
  isValidPairKey,
  makePairKey,
} from "./remote-protocol.js";

const state = {
  deviceName: "",
  messages: [],
  files: [],
};

const activeUploads = new Map();
const autoDownloadedIds = new Set();
let ws = null;
let reconnectTimer = null;
let toastTimer = null;
let paired = false;
let mode = "lan";
let remoteClient = null;
let signalingAvailable = false;
let qrReconnectTimer = null;
let boundQrExpanded = false;

const STORAGE_PAIR_KEY = "hc_pair_key";
const STORAGE_BOUND_PHONE = "hc_bound_phone";

function safeStorageGet(key) {
  try { return localStorage.getItem(key); } catch { return null; }
}

function safeStorageSet(key, value) {
  try { localStorage.setItem(key, value); } catch { /* ignore */ }
}

function safeStorageRemove(key) {
  try { localStorage.removeItem(key); } catch { /* ignore */ }
}

function getOrCreatePairKey(forceNew = false) {
  if (!forceNew) {
    const existing = safeStorageGet(STORAGE_PAIR_KEY);
    if (isValidPairKey(existing)) return existing;
  }
  const fresh = makePairKey();
  safeStorageSet(STORAGE_PAIR_KEY, fresh);
  return fresh;
}

const el = {
  pairView: document.getElementById("pair-view"),
  appView: document.getElementById("app-view"),
  modeLanBtn: document.getElementById("mode-lan-btn"),
  modeRemoteBtn: document.getElementById("mode-remote-btn"),
  pairHeading: document.getElementById("pair-heading"),
  pairDesc: document.getElementById("pair-desc"),
  pcQrPanel: document.getElementById("pc-qr-panel"),
  boundSummary: document.getElementById("bound-summary"),
  pcQrFrame: document.getElementById("pc-qr-frame") || document.querySelector(".qr-frame"),
  pcQrImg: document.getElementById("pc-qr-img"),
  pcQrStatus: document.getElementById("pc-qr-status"),
  pcQrMetaText: document.getElementById("pc-qr-meta-text"),
  pcQrRoomWrap: document.getElementById("pc-qr-room-wrap"),
  pcQrRoom: document.getElementById("pc-qr-room"),
  toggleQrBtn: document.getElementById("toggle-qr-btn"),
  pcQrRefreshBtn: document.getElementById("pc-qr-refresh-btn"),
  unbindBtn: document.getElementById("unbind-btn"),
  lanHandoffPanel: document.getElementById("lan-handoff-panel"),
  lanHandoffDesc: document.getElementById("lan-handoff-desc"),
  handoffActions: document.getElementById("handoff-actions"),
  lanDirectLink: document.getElementById("lan-direct-link"),
  useWebRtcBtn: document.getElementById("use-webrtc-btn"),
  pairForm: document.getElementById("pair-form"),
  pinInput: document.getElementById("pin-input"),
  pairSubmit: document.getElementById("pair-submit"),
  pairError: document.getElementById("pair-error"),
  deviceSubtitle: document.getElementById("device-subtitle"),
  connBadge: document.getElementById("conn-badge"),
  connText: document.getElementById("conn-text"),
  dropZone: document.getElementById("drop-zone"),
  fileInput: document.getElementById("file-input"),
  pickFilesBtn: document.getElementById("pick-files-btn"),
  msgForm: document.getElementById("message-form"),
  msgInput: document.getElementById("msg-input"),
  msgList: document.getElementById("message-list"),
  msgEmpty: document.getElementById("message-empty"),
  fileList: document.getElementById("file-list"),
  fileEmpty: document.getElementById("file-empty"),
  autoDownloadToggle: document.getElementById("auto-download-toggle"),
  downloadAllBtn: document.getElementById("download-all-btn"),
  toast: document.getElementById("toast"),
};

function showToast(text) {
  el.toast.textContent = text;
  el.toast.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => {
    el.toast.hidden = true;
  }, 2600);
}

function setConnectionUi(online, label) {
  el.connBadge.classList.toggle("online", online);
  el.connText.textContent = label;
}

function setPairedView(isPaired) {
  paired = isPaired;
  el.pairView.hidden = isPaired;
  el.appView.hidden = !isPaired;
  if (isPaired) {
    el.pairError.hidden = true;
  }
}

function applySnapshot(snapshot) {
  state.deviceName = snapshot.deviceName || "";
  state.messages = Array.isArray(snapshot.messages) ? snapshot.messages : [];
  state.files = Array.isArray(snapshot.files) ? snapshot.files : [];
  if (state.deviceName) {
    el.deviceSubtitle.textContent = `已连接：${state.deviceName}`;
  }
  renderAll();
}

function renderAll() {
  renderMessages();
  renderFiles();
}

function renderMessages() {
  el.msgList.replaceChildren();
  const items = state.messages.slice().reverse();
  el.msgEmpty.hidden = items.length > 0;
  for (const msg of items) {
    const li = document.createElement("li");
    li.className = "item-row";

    const top = document.createElement("div");
    top.className = "item-top";
    const dir = document.createElement("span");
    dir.className = "status-tag";
    dir.textContent = msg.direction === "PC_TO_PHONE" ? "发给手机" : "来自手机";

    const copyBtn = document.createElement("button");
    copyBtn.type = "button";
    copyBtn.className = "btn small";
    copyBtn.textContent = "复制";
    copyBtn.addEventListener("click", () => copyText(msg.content));
    top.append(dir, copyBtn);

    const body = document.createElement("p");
    body.className = "msg-content";
    body.textContent = msg.content;
    li.append(top, body);
    el.msgList.append(li);
  }
}

function setMode(nextMode) {
  mode = nextMode === "remote" ? "remote" : "lan";
  const isRemote = mode === "remote";
  el.modeLanBtn.classList.toggle("active", !isRemote);
  el.modeLanBtn.setAttribute("aria-selected", String(!isRemote));
  el.modeRemoteBtn.classList.toggle("active", isRemote);
  el.modeRemoteBtn.setAttribute("aria-selected", String(isRemote));
  el.modeRemoteBtn.textContent = signalingAvailable ? "扫码连接 / 跨网" : "跨网 P2P";
  if (isRemote && signalingAvailable) {
    el.pairHeading.textContent = safeStorageGet(STORAGE_BOUND_PHONE)
      ? "等待已绑定手机上线"
      : "扫码绑定电脑（仅需一次）";
    el.pairDesc.textContent = "绑定一次后，以后打开本页无需输网址或配对码；同局域网自动直连高速传输，跨网自动走 P2P。";
    el.pcQrPanel.hidden = false;
  } else {
    el.pcQrPanel.hidden = true;
    el.lanHandoffPanel.hidden = true;
    el.pairHeading.textContent = isRemote ? "输入手机上的 6 位房间码" : "输入手机上的 6 位配对码";
    el.pairDesc.textContent = isRemote
      ? "通过信令服务器握手后建立 WebRTC P2P 直连，文件不经过云服务器带宽。"
      : "与手机连接同一 Wi-Fi 或热点后，输入 App 上显示的配对码建立本次会话。";
  }
  el.pairError.hidden = true;
}

function getFileDownloadHref(file) {
  if (mode === "remote") {
    return file.downloadUrl || remoteClient?.getDownloadUrl(file.id) || null;
  }
  return file.status !== "CANCELLED" ? `/api/files/${encodeURIComponent(file.id)}/download` : null;
}

function renderFiles() {
  el.fileList.replaceChildren();
  const items = state.files.slice().reverse();
  el.fileEmpty.hidden = items.length > 0;

  const downloadable = items.filter((f) => f.direction === "PHONE_TO_PC" && Boolean(getFileDownloadHref(f)));
  el.downloadAllBtn.disabled = downloadable.length === 0;

  for (const file of items) {
    const li = document.createElement("li");
    li.className = "item-row";

    const top = document.createElement("div");
    top.className = "item-top";
    const nameEl = document.createElement("span");
    nameEl.className = "item-name";
    nameEl.textContent = file.name;
    nameEl.title = file.name;

    const statusEl = document.createElement("span");
    statusEl.className = `status-tag ${String(file.status || "").toLowerCase()}`;
    statusEl.textContent = statusText(file.status);
    top.append(nameEl, statusEl);

    const meta = document.createElement("div");
    meta.className = "item-meta";
    const parts = [directionText(file.direction), formatBytes(file.sizeBytes)];
    const speed = formatSpeed(file.speedBytesPerSec);
    if (speed && file.status === "TRANSFERRING") parts.push(speed);
    if (file.status === "TRANSFERRING" && file.sizeBytes > 0) {
      parts.push(`${Math.min(100, Math.round((file.transferredBytes / file.sizeBytes) * 100))}%`);
    }
    meta.textContent = parts.join(" · ");
    li.append(top, meta);

    if (file.status === "TRANSFERRING") {
      const progress = document.createElement("progress");
      progress.setAttribute("aria-label", `${file.name} 传输进度`);
      if (file.sizeBytes > 0) {
        progress.max = file.sizeBytes;
        progress.value = Math.min(file.transferredBytes, file.sizeBytes);
      }
      li.append(progress);
    }

    if (file.sha256) {
      const sha = document.createElement("div");
      sha.className = "item-meta mono";
      sha.textContent = `SHA-256: ${file.sha256.slice(0, 16)}...`;
      li.append(sha);
    }

    if (file.error) {
      const err = document.createElement("div");
      err.className = "error-text";
      err.textContent = file.error;
      li.append(err);
    }

    const actions = document.createElement("div");
    actions.className = "item-actions";
    const downloadHref = file.direction === "PHONE_TO_PC" ? getFileDownloadHref(file) : null;
    if (downloadHref) {
      const dlBtn = document.createElement("a");
      dlBtn.className = "btn primary small";
      dlBtn.href = downloadHref;
      dlBtn.download = file.name;
      dlBtn.textContent = "下载";
      actions.append(dlBtn);
    }
    if (file.status === "TRANSFERRING" || file.status === "QUEUED") {
      const cancelBtn = document.createElement("button");
      cancelBtn.type = "button";
      cancelBtn.className = "btn danger small";
      cancelBtn.textContent = "取消";
      cancelBtn.addEventListener("click", () => cancelTransfer(file.id));
      actions.append(cancelBtn);
    }
    if (actions.childElementCount > 0) {
      li.append(actions);
    }
    el.fileList.append(li);
  }
}

async function copyText(text) {
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
    } else {
      const helper = document.createElement("textarea");
      helper.value = text;
      helper.className = "visually-hidden";
      document.body.append(helper);
      helper.select();
      document.execCommand("copy");
      helper.remove();
    }
    showToast("已复制到剪贴板");
  } catch {
    showToast("复制失败，请手动选择文本");
  }
}

async function pair(payload) {
  el.pairSubmit.disabled = true;
  el.pairError.hidden = true;
  try {
    const res = await fetch("/api/pair", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload),
    });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) {
      el.pairError.textContent = data.error || "配对失败，请重试";
      el.pairError.hidden = false;
      setPairedView(false);
      return false;
    }
    setPairedView(true);
    await loadState();
    connectWebSocket();
    showToast("已连接到手机");
    return true;
  } catch {
    el.pairError.textContent = "无法连接手机服务，请检查同一局域网连接";
    el.pairError.hidden = false;
    return false;
  } finally {
    el.pairSubmit.disabled = false;
  }
}

async function loadState() {
  const res = await fetch("/api/state", { cache: "no-store" });
  if (res.status === 401) {
    setPairedView(false);
    setConnectionUi(false, "未连接");
    return false;
  }
  if (!res.ok) return false;
  const snapshot = await res.json();
  setPairedView(true);
  applySnapshot(snapshot);
  return true;
}

function connectWebSocket() {
  if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) {
    return;
  }
  clearTimeout(reconnectTimer);
  const proto = location.protocol === "https:" ? "wss:" : "ws:";
  ws = new WebSocket(`${proto}//${location.host}/ws`);
  ws.addEventListener("open", () => {
    setConnectionUi(true, "已连接");
    loadState();
  });
  ws.addEventListener("message", (event) => {
    try {
      const payload = JSON.parse(event.data);
      const next = applyWsEvent(state, payload);
      state.messages = next.messages;
      state.files = next.files;
      renderAll();

      if (payload.type === "file_added" && payload.file?.direction === "PHONE_TO_PC") {
        if (el.autoDownloadToggle.checked && !autoDownloadedIds.has(payload.file.id)) {
          autoDownloadedIds.add(payload.file.id);
          triggerBrowserDownload(payload.file);
        }
        showToast(`收到手机文件：${payload.file.name}`);
      } else if (payload.type === "message" && payload.message?.direction === "PHONE_TO_PC") {
        showToast("收到来自手机的新文本");
      } else if (payload.type === "cleared") {
        autoDownloadedIds.clear();
        showToast("会话已清空");
      }
    } catch {
      // Ignore malformed event payloads
    }
  });
  ws.addEventListener("close", () => {
    setConnectionUi(false, paired ? "重连中..." : "未连接");
    ws = null;
    if (paired) {
      reconnectTimer = setTimeout(connectWebSocket, 2000);
    }
  });
}

function triggerBrowserDownload(file) {
  const href = getFileDownloadHref(file);
  if (!href) return;
  const link = document.createElement("a");
  link.href = href;
  link.download = file.name;
  document.body.append(link);
  link.click();
  link.remove();
}

function downloadAll() {
  const list = state.files.filter((f) => f.direction === "PHONE_TO_PC" && Boolean(getFileDownloadHref(f)));
  list.forEach((file, idx) => {
    setTimeout(() => triggerBrowserDownload(file), idx * 300);
  });
  if (list.length > 0) {
    showToast(`已触发下载 ${list.length} 个文件`);
  }
}

async function cancelTransfer(id) {
  if (mode === "remote") {
    remoteClient?.cancelTransfer(id);
    showToast("已取消传输");
    return;
  }
  const xhr = activeUploads.get(id);
  if (xhr) {
    xhr.abort();
    activeUploads.delete(id);
  }
  await fetch(`/api/transfers/${encodeURIComponent(id)}`, { method: "DELETE" }).catch(() => {});
  await loadState().catch(() => {});
  showToast("已取消传输");
}

async function uploadFiles(fileList) {
  const files = Array.from(fileList || []);
  for (const file of files) {
    if (mode === "remote") {
      try {
        await remoteClient.sendFile(file);
        showToast(`已发送：${file.name}`);
      } catch (err) {
        showToast(err?.message || "发送失败");
      }
    } else {
      await uploadSingleFile(file);
    }
  }
}

async function uploadSingleFile(file) {
  const transferId = makeTransferId();
  const sha256 = await computeFastFileSha256(file).catch(() => null);

  state.files = [
    ...state.files,
    {
      id: transferId,
      direction: "PC_TO_PHONE",
      name: file.name,
      mimeType: file.type || "application/octet-stream",
      sizeBytes: file.size,
      sha256,
      status: "TRANSFERRING",
      transferredBytes: 0,
      speedBytesPerSec: 0,
      timestampMs: Date.now(),
    },
  ];
  renderFiles();

  await new Promise((resolve) => {
    const xhr = new XMLHttpRequest();
    activeUploads.set(transferId, xhr);
    const startMs = performance.now();
    let lastProgressRenderMs = 0;

    xhr.open("POST", "/api/files/upload");
    xhr.setRequestHeader("X-File-Name", encodeURIComponent(file.name));
    xhr.setRequestHeader("X-File-Size", String(file.size));
    xhr.setRequestHeader("X-Mime-Type", file.type || "application/octet-stream");
    xhr.setRequestHeader("X-Transfer-Id", transferId);
    if (sha256) xhr.setRequestHeader("X-Sha256", sha256);

    xhr.upload.addEventListener("progress", (evt) => {
      if (!evt.lengthComputable) return;
      const nowMs = performance.now();
      if (evt.loaded < evt.total && nowMs - lastProgressRenderMs < 120) return;
      lastProgressRenderMs = nowMs;
      const elapsedSec = Math.max(0.05, (nowMs - startMs) / 1000);
      const speed = Math.round(evt.loaded / elapsedSec);
      const next = applyWsEvent(state, {
        type: "progress",
        transferId,
        transferredBytes: evt.loaded,
        speedBytesPerSec: speed,
        status: "TRANSFERRING",
      });
      state.files = next.files;
      renderFiles();
    });

    xhr.addEventListener("load", () => {
      activeUploads.delete(transferId);
      if (xhr.status >= 200 && xhr.status < 300) {
        try {
          const saved = JSON.parse(xhr.responseText);
          const next = applyWsEvent(state, { type: "completed", transferId, file: saved });
          state.files = next.files;
          renderFiles();
        } catch {
          loadState();
        }
        showToast(`已发送：${file.name}`);
      } else {
        let error = "上传失败";
        try {
          error = JSON.parse(xhr.responseText).error || error;
        } catch {
          // keep default message
        }
        const next = applyWsEvent(state, { type: "failed", transferId, error });
        state.files = next.files;
        renderFiles();
        showToast(`${file.name}：${error}`);
      }
      resolve();
    });

    xhr.addEventListener("error", () => {
      activeUploads.delete(transferId);
      const next = applyWsEvent(state, { type: "failed", transferId, error: "网络中断" });
      state.files = next.files;
      renderFiles();
      resolve();
    });

    xhr.addEventListener("abort", () => {
      activeUploads.delete(transferId);
      const next = applyWsEvent(state, { type: "cancelled", transferId, error: "已取消" });
      state.files = next.files;
      renderFiles();
      resolve();
    });

    xhr.send(file);
  });
}

function createRemoteClient() {
  return new RemoteClient({
    onStatus: (online, label) => setConnectionUi(online, label),
    onError: (text) => {
      el.pairError.textContent = text;
      el.pairError.hidden = false;
      if (el.pcQrPanel && !el.pcQrPanel.hidden) {
        el.pcQrStatus.textContent = text;
      }
    },
    onBoundJoined: (msg) => {
      clearTimeout(qrReconnectTimer);
      el.pcQrPanel.hidden = false;
      el.pcQrFrame?.classList.remove("expired");
      el.lanHandoffPanel.hidden = true;
      const savedPhone = safeStorageGet(STORAGE_BOUND_PHONE);
      if (msg?.paired && msg?.peerDeviceName) {
        safeStorageSet(STORAGE_BOUND_PHONE, msg.peerDeviceName);
      }
      const phoneLabel = msg?.peerDeviceName || savedPhone;
      renderBoundControls(phoneLabel, Boolean(msg?.paired));
    },
    onHostRoomCreated: (roomCode) => {
      clearTimeout(qrReconnectTimer);
      el.pcQrPanel.hidden = false;
      el.pcQrFrame?.classList.remove("expired");
      el.lanHandoffPanel.hidden = true;
      if (el.pcQrRoomWrap) el.pcQrRoomWrap.hidden = false;
      el.pcQrRoom.textContent = roomCode;
      el.pcQrStatus.textContent = "二维码有效，等待手机 App 扫码...";
      el.pcQrImg.src = `/api/qr?room=${encodeURIComponent(roomCode)}&t=${Date.now()}`;
    },
    onHostDisconnected: () => {
      if (paired || !signalingAvailable || mode !== "remote") return;
      el.pcQrFrame?.classList.add("expired");
      el.lanHandoffPanel.hidden = true;
      el.pcQrStatus.textContent = "连接已断开，正在自动重连...";
      clearTimeout(qrReconnectTimer);
      qrReconnectTimer = setTimeout(() => {
        if (!paired && signalingAvailable && mode === "remote") {
          startBoundHost();
        }
      }, 1500);
    },
    onPeerJoined: (name) => {
      state.deviceName = name;
      safeStorageSet(STORAGE_BOUND_PHONE, name);
      renderBoundControls(name, true);
      el.pcQrStatus.textContent = `${name} 已上线，正在协商连接...`;
    },
    onLanOffer: (payload) => handleLanOffer(payload),
    onChannelOpen: () => {
      setPairedView(true);
      showToast("P2P 通道已建立");
    },
    onPeerHello: (name) => {
      state.deviceName = name;
      el.deviceSubtitle.textContent = `跨网已连接：${name}`;
    },
    onPeerLeft: () => {
      showToast("手机已离开房间");
      if (!paired && signalingAvailable && mode === "remote") {
        el.pcQrStatus.textContent = "手机已断开，请重新扫码";
        el.lanHandoffPanel.hidden = true;
      }
    },
    onEvent: (payload) => {
      const next = applyWsEvent(state, payload);
      state.messages = next.messages;
      state.files = next.files;
      renderAll();
      if (payload.type === "completed" && payload.file?.direction === "PHONE_TO_PC") {
        if (el.autoDownloadToggle.checked && !autoDownloadedIds.has(payload.file.id)) {
          autoDownloadedIds.add(payload.file.id);
          triggerBrowserDownload(payload.file);
        }
        showToast(`已接收：${payload.file.name}`);
      } else if (payload.type === "message" && payload.message?.direction === "PHONE_TO_PC") {
        showToast("收到来自手机的新文本");
      }
    },
  });
}

async function probeLanUrl(targetUrl) {
  let probeUrl;
  try {
    probeUrl = new URL("/api/ping", targetUrl).toString();
  } catch {
    return false;
  }
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 1500);
  try {
    const res = await fetch(probeUrl, {
      method: "GET",
      mode: "cors",
      cache: "no-store",
      signal: controller.signal,
    });
    if (!res.ok) return false;
    const data = await res.json().catch(() => null);
    return Boolean(data?.ok);
  } catch {
    return false;
  } finally {
    clearTimeout(timer);
  }
}

async function handleLanOffer(payload) {
  const urls = filterSafeHttpUrls(payload?.urls);
  if (urls.length === 0) {
    el.pcQrStatus.textContent = "未收到可用局域网地址，正在尝试跨网 P2P...";
    remoteClient?.requestWebRtc();
    return;
  }
  const deviceLabel = payload?.deviceName || "手机";
  el.pcQrStatus.textContent = `已连接 ${deviceLabel}，正在检测局域网直连...`;
  for (const url of urls) {
    if (await probeLanUrl(url)) {
      el.pcQrStatus.textContent = "检测到局域网直连，正在进入高速传输页...";
      location.assign(url);
      return;
    }
  }
  el.lanDirectLink.href = urls[0];
  if (el.handoffActions) {
    el.handoffActions.querySelectorAll(".extra-lan-link").forEach((node) => node.remove());
    urls.slice(1, 3).forEach((extraUrl, idx) => {
      const a = document.createElement("a");
      a.className = "btn secondary small extra-lan-link";
      a.href = extraUrl;
      a.textContent = `备用地址 ${idx + 2}`;
      el.handoffActions.insertBefore(a, el.useWebRtcBtn);
    });
  }
  el.lanHandoffDesc.textContent = `${deviceLabel} 已就绪（浏览器限制自动探测局域网时，可点击直连或改用跨网 P2P）：`;
  el.lanHandoffPanel.hidden = false;
  el.pcQrStatus.textContent = "请选择连接方式";
}

function renderBoundControls(phoneLabel, isPeerOnline) {
  const key = getOrCreatePairKey(false);
  el.pcQrImg.src = `/api/bind-qr?key=${encodeURIComponent(key)}&t=${Date.now()}`;
  if (el.pcQrRoomWrap) el.pcQrRoomWrap.hidden = true;
  if (phoneLabel) {
    el.pairHeading.textContent = isPeerOnline ? `已连接：${phoneLabel}` : "等待已绑定手机上线";
    el.boundSummary.textContent = `已绑定设备：${phoneLabel}（打开手机 App 自动重连）`;
    el.boundSummary.hidden = false;
    el.toggleQrBtn.hidden = false;
    el.unbindBtn.hidden = false;
    el.toggleQrBtn.textContent = boundQrExpanded ? "隐藏二维码" : "显示绑定二维码";
    el.pcQrFrame.hidden = !boundQrExpanded;
    el.pcQrStatus.textContent = isPeerOnline
      ? "正在获取手机局域网直连信息..."
      : "打开手机 App 即可自动连接，无需扫码或输入配对码";
  } else {
    el.pairHeading.textContent = "扫码绑定电脑（仅需一次）";
    el.boundSummary.hidden = true;
    el.toggleQrBtn.hidden = true;
    el.unbindBtn.hidden = true;
    el.pcQrFrame.hidden = false;
    el.pcQrStatus.textContent = "打开手机 App 点「扫码绑定电脑」扫一次即可";
  }
}

async function startBoundHost(forceNewKey = false) {
  if (!signalingAvailable) return;
  clearTimeout(qrReconnectTimer);
  el.pairError.hidden = true;
  el.lanHandoffPanel.hidden = true;
  if (forceNewKey) {
    safeStorageRemove(STORAGE_BOUND_PHONE);
    boundQrExpanded = true;
  }
  const key = getOrCreatePairKey(forceNewKey);
  el.pcQrFrame?.classList.remove("expired");
  el.pcQrImg.src = `/api/bind-qr?key=${encodeURIComponent(key)}&t=${Date.now()}`;
  const savedPhone = safeStorageGet(STORAGE_BOUND_PHONE);
  renderBoundControls(savedPhone, false);
  el.pcQrStatus.textContent = savedPhone ? "正在连接云端信令..." : "正在建立绑定通道...";
  remoteClient = createRemoteClient();
  try {
    await remoteClient.joinBound(key);
  } catch (err) {
    const text = err?.message || "无法连接信令服务器";
    el.pcQrStatus.textContent = text;
    el.pairError.textContent = text;
    el.pairError.hidden = false;
  }
}

async function connectRemote(roomCode) {
  el.pairSubmit.disabled = true;
  el.pairError.hidden = true;
  el.pcQrPanel.hidden = true;
  remoteClient = createRemoteClient();
  try {
    await remoteClient.connect(roomCode);
    setPairedView(true);
    return true;
  } catch (err) {
    el.pairError.textContent = err?.message || "无法连接跨网房间";
    el.pairError.hidden = false;
    setPairedView(false);
    return false;
  } finally {
    el.pairSubmit.disabled = false;
  }
}

function bindEvents() {
  el.modeLanBtn.addEventListener("click", () => {
    clearTimeout(qrReconnectTimer);
    remoteClient?.disconnect();
    remoteClient = null;
    setMode("lan");
  });
  el.modeRemoteBtn.addEventListener("click", () => {
    setMode("remote");
    if (signalingAvailable && !paired && !extractRoomFromSearch(location.search)) {
      startBoundHost(false);
    }
  });
  el.toggleQrBtn?.addEventListener("click", () => {
    boundQrExpanded = !boundQrExpanded;
    el.pcQrFrame.hidden = !boundQrExpanded;
    el.toggleQrBtn.textContent = boundQrExpanded ? "隐藏二维码" : "显示绑定二维码";
  });
  el.pcQrRefreshBtn.addEventListener("click", () => startBoundHost(true));
  el.unbindBtn?.addEventListener("click", () => {
    safeStorageRemove(STORAGE_BOUND_PHONE);
    boundQrExpanded = true;
    showToast("已解除绑定，请重新扫码");
    startBoundHost(true);
  });
  el.useWebRtcBtn.addEventListener("click", () => {
    el.lanHandoffPanel.hidden = true;
    el.pcQrStatus.textContent = "正在请求手机建立跨网 P2P 连接...";
    remoteClient?.requestWebRtc();
  });

  el.pairForm.addEventListener("submit", (e) => {
    e.preventDefault();
    const code = el.pinInput.value.replace(/\D/g, "");
    if (code.length !== 6) {
      el.pairError.textContent = mode === "remote" ? "请输入 6 位数字房间码" : "请输入 6 位数字配对码";
      el.pairError.hidden = false;
      return;
    }
    if (mode === "remote") {
      connectRemote(code);
    } else {
      pair({ code });
    }
  });

  el.pickFilesBtn.addEventListener("click", () => el.fileInput.click());
  el.fileInput.addEventListener("change", () => {
    if (el.fileInput.files?.length) {
      uploadFiles(el.fileInput.files);
      el.fileInput.value = "";
    }
  });

  for (const evtName of ["dragenter", "dragover"]) {
    el.dropZone.addEventListener(evtName, (e) => {
      e.preventDefault();
      el.dropZone.classList.add("drag-over");
    });
  }
  for (const evtName of ["dragleave", "drop"]) {
    el.dropZone.addEventListener(evtName, (e) => {
      e.preventDefault();
      el.dropZone.classList.remove("drag-over");
    });
  }
  el.dropZone.addEventListener("drop", (e) => {
    if (e.dataTransfer?.files?.length) {
      uploadFiles(e.dataTransfer.files);
    }
  });

  el.msgForm.addEventListener("submit", async (e) => {
    e.preventDefault();
    const content = el.msgInput.value.trim();
    if (!content) return;
    if (mode === "remote") {
      remoteClient?.sendMessage(content);
      el.msgInput.value = "";
      showToast("文本已发送");
      return;
    }
    const res = await fetch("/api/messages", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ content }),
    });
    if (res.ok) {
      el.msgInput.value = "";
      showToast("文本已发送");
      const msg = await res.json();
      const next = applyWsEvent(state, { type: "message", message: msg });
      state.messages = next.messages;
      renderMessages();
    } else if (res.status === 401) {
      setPairedView(false);
    } else {
      showToast("发送失败，请重试");
    }
  });

  el.msgInput.addEventListener("keydown", (e) => {
    if ((e.ctrlKey || e.metaKey) && e.key === "Enter") {
      el.msgForm.requestSubmit();
    }
  });

  el.downloadAllBtn.addEventListener("click", downloadAll);
}

async function init() {
  bindEvents();
  const roomFromUrl = extractRoomFromSearch(location.search);
  const modeMeta = document.querySelector('meta[name="hc-mode"]')?.getAttribute("content");
  let healthOk = false;
  if (modeMeta === "remote") {
    healthOk = true;
  } else if (modeMeta !== "lan" && !roomFromUrl) {
    healthOk = await fetch("/healthz", { cache: "no-store" })
      .then((r) => (r.ok ? r.json() : null))
      .then((d) => Boolean(d?.ok))
      .catch(() => false);
  }
  const initialMode = detectInitialMode(location.search, healthOk);
  signalingAvailable = healthOk;
  setMode(initialMode);

  if (initialMode === "remote") {
    if (roomFromUrl) {
      el.pinInput.value = roomFromUrl;
      await connectRemote(roomFromUrl);
    } else if (signalingAvailable) {
      await startBoundHost(false);
    } else {
      el.pinInput.focus();
    }
    return;
  }

  const urlToken = extractTokenFromSearch(location.search);
  if (urlToken) {
    history.replaceState({}, "", "/");
    const ok = await pair({ token: urlToken });
    if (ok) return;
  }
  const hasSession = await loadState().catch(() => false);
  if (hasSession) {
    connectWebSocket();
  } else {
    el.pinInput.focus();
  }
}

init();
