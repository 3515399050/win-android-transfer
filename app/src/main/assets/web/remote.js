import { computeFileSha256, makeTransferId, sha256HexSync } from "./helpers.js";
import {
  CHUNK_SIZE,
  HIGH_WATER_MARK,
  LOW_WATER_MARK,
  decodeChunkFrame,
  encodeChunkFrame,
  fileTagFromId,
} from "./remote-protocol.js";

export class RemoteClient {
  constructor(callbacks) {
    this.cb = callbacks;
    this.ws = null;
    this.pc = null;
    this.dc = null;
    this.room = "";
    this.boundMode = false;
    this.iceServers = [];
    this.pingTimer = null;
    this.incomingByTag = new Map();
    this.cancelledIds = new Set();
    this.objectUrls = new Map();
    this.connected = false;
  }

  async connect(roomCode) {
    this.disconnect();
    this.room = roomCode;
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    const wsUrl = `${proto}//${location.host}/ws`;
    this.cb.onStatus?.(false, "连接信令中...");

    await new Promise((resolve, reject) => {
      const ws = new WebSocket(wsUrl);
      this.ws = ws;
      let settled = false;

      ws.addEventListener("open", () => {
        this.startHeartbeat(ws);
        ws.send(JSON.stringify({
          type: "join_room",
          room: roomCode,
          deviceName: navigator.platform || "Windows 浏览器",
        }));
      });

      ws.addEventListener("message", async (evt) => {
        let msg;
        try { msg = JSON.parse(evt.data); } catch { return; }

        if (msg.type === "error") {
          const text = msg.error || "信令连接失败";
          this.cb.onError?.(text);
          if (!settled) {
            settled = true;
            reject(new Error(text));
          }
          return;
        }
        if (msg.type === "joined") {
          this.setupPeerConnection(msg.iceServers || []);
          this.cb.onStatus?.(false, "P2P 打洞中...");
          if (!settled) {
            settled = true;
            resolve();
          }
          return;
        }
        if (msg.type === "signal" && msg.payload) {
          await this.handleSignal(msg.payload);
          return;
        }
        if (msg.type === "peer_left") {
          this.connected = false;
          this.cb.onStatus?.(false, "手机已断开");
          this.cb.onPeerLeft?.();
        }
      });

      ws.addEventListener("error", () => {
        if (!settled) {
          settled = true;
          reject(new Error("无法连接信令服务器"));
        }
      });

      ws.addEventListener("close", () => {
        this.stopHeartbeat();
        if (!this.connected) {
          this.cb.onStatus?.(false, "信令已断开");
        }
      });
    });
  }

  async hostPairRoom() {
    this.disconnect();
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    const wsUrl = `${proto}//${location.host}/ws`;
    this.cb.onStatus?.(false, "等待手机扫码...");

    await new Promise((resolve, reject) => {
      const ws = new WebSocket(wsUrl);
      this.ws = ws;
      let settled = false;

      ws.addEventListener("open", () => {
        this.startHeartbeat(ws);
        ws.send(JSON.stringify({
          type: "create_room",
          deviceName: navigator.userAgent.includes("Edg") ? "Edge 浏览器" : "Windows 浏览器",
        }));
      });

      ws.addEventListener("message", async (evt) => {
        let msg;
        try { msg = JSON.parse(evt.data); } catch { return; }

        if (msg.type === "error") {
          const text = msg.error || "创建扫码房间失败";
          this.cb.onError?.(text);
          if (!settled) {
            settled = true;
            reject(new Error(text));
          }
          return;
        }
        if (msg.type === "room_created") {
          this.room = msg.room || "";
          this.iceServers = msg.iceServers || [];
          this.cb.onHostRoomCreated?.(this.room, this.iceServers);
          if (!settled) {
            settled = true;
            resolve(this.room);
          }
          return;
        }
        if (msg.type === "peer_joined") {
          this.setupPeerConnection(this.iceServers);
          this.cb.onPeerJoined?.(msg.deviceName || "Android 设备");
          return;
        }
        if (msg.type === "signal" && msg.payload) {
          if (msg.payload.type === "lan_offer") {
            this.cb.onLanOffer?.(msg.payload);
            return;
          }
          await this.handleSignal(msg.payload);
          return;
        }
        if (msg.type === "peer_left") {
          this.connected = false;
          this.cb.onStatus?.(false, "手机已断开");
          this.cb.onPeerLeft?.();
        }
      });

      ws.addEventListener("error", () => {
        if (!settled) {
          settled = true;
          reject(new Error("无法连接信令服务器"));
        }
      });

      ws.addEventListener("close", () => {
        this.stopHeartbeat();
        if (!this.connected) {
          this.cb.onStatus?.(false, "信令已断开");
          if (ws === this.ws) {
            this.cb.onHostDisconnected?.();
          }
        }
      });
    });
  }

  startHeartbeat(ws) {
    this.stopHeartbeat();
    this.pingTimer = setInterval(() => {
      if (ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify({ type: "ping" }));
      }
    }, 20_000);
  }

  stopHeartbeat() {
    if (this.pingTimer) {
      clearInterval(this.pingTimer);
      this.pingTimer = null;
    }
  }

  async joinBound(pairKey) {
    this.disconnect();
    this.boundMode = true;
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    const wsUrl = `${proto}//${location.host}/ws`;
    this.cb.onStatus?.(false, "连接云端信令中...");

    await new Promise((resolve, reject) => {
      const ws = new WebSocket(wsUrl);
      this.ws = ws;
      let settled = false;

      ws.addEventListener("open", () => {
        this.startHeartbeat(ws);
        ws.send(JSON.stringify({
          type: "join_bound",
          pairKey,
          role: "pc",
          deviceName: navigator.userAgent.includes("Edg") ? "Edge 浏览器" : "Windows 浏览器",
        }));
      });

      ws.addEventListener("message", async (evt) => {
        let msg;
        try { msg = JSON.parse(evt.data); } catch { return; }

        if (msg.type === "error") {
          const text = msg.error || "绑定连接失败";
          this.cb.onError?.(text);
          if (!settled) {
            settled = true;
            reject(new Error(text));
          }
          return;
        }
        if (msg.type === "bound_joined") {
          this.iceServers = msg.iceServers || [];
          this.cb.onBoundJoined?.(msg);
          if (!settled) {
            settled = true;
            resolve(msg);
          }
          return;
        }
        if (msg.type === "peer_online") {
          this.iceServers = msg.iceServers || this.iceServers;
          this.setupPeerConnection(this.iceServers);
          this.cb.onPeerJoined?.(msg.deviceName || "Android 设备");
          return;
        }
        if (msg.type === "signal" && msg.payload) {
          if (msg.payload.type === "lan_offer") {
            this.cb.onLanOffer?.(msg.payload);
            return;
          }
          await this.handleSignal(msg.payload);
          return;
        }
        if (msg.type === "peer_left") {
          this.connected = false;
          this.cb.onStatus?.(false, "等待手机上线...");
          this.cb.onPeerLeft?.();
        }
      });

      ws.addEventListener("error", () => {
        if (!settled) {
          settled = true;
          reject(new Error("无法连接信令服务器"));
        }
      });

      ws.addEventListener("close", () => {
        this.stopHeartbeat();
        if (!this.connected) {
          this.cb.onStatus?.(false, "信令已断开");
          if (ws === this.ws) {
            this.cb.onHostDisconnected?.();
          }
        }
      });
    });
  }

  requestWebRtc() {
    if (this.ws?.readyState === WebSocket.OPEN && (this.room || this.boundMode)) {
      this.ws.send(JSON.stringify({
        type: "signal",
        room: this.room || undefined,
        payload: { type: "request_webrtc" },
      }));
      this.cb.onStatus?.(false, "P2P 打洞中...");
    }
  }

  setupPeerConnection(iceServers) {
    this.pc = new RTCPeerConnection({ iceServers });
    this.pc.addEventListener("icecandidate", (evt) => {
      if (evt.candidate && this.ws?.readyState === WebSocket.OPEN) {
        this.ws.send(JSON.stringify({
          type: "signal",
          room: this.room,
          payload: { type: "ice", candidate: evt.candidate.toJSON() },
        }));
      }
    });
    this.pc.addEventListener("connectionstatechange", () => {
      const s = this.pc?.connectionState;
      if (s === "connected") {
        this.connected = true;
        this.reportTransportType();
      } else if (s === "disconnected" || s === "failed" || s === "closed") {
        this.connected = false;
        this.cb.onStatus?.(false, s === "failed" ? "打洞失败，可配置 TURN 兜底" : "连接已断开");
      }
    });
    this.pc.addEventListener("datachannel", (evt) => {
      this.bindDataChannel(evt.channel);
    });
  }

  async handleSignal(payload) {
    if (!this.pc) return;
    if (payload.type === "offer") {
      await this.pc.setRemoteDescription({ type: "offer", sdp: payload.sdp });
      const answer = await this.pc.createAnswer();
      await this.pc.setLocalDescription(answer);
      this.ws?.send(JSON.stringify({
        type: "signal",
        room: this.room,
        payload: { type: "answer", sdp: answer.sdp },
      }));
    } else if (payload.type === "ice" && payload.candidate) {
      await this.pc.addIceCandidate(payload.candidate).catch(() => {});
    }
  }

  bindDataChannel(dc) {
    this.dc = dc;
    dc.binaryType = "arraybuffer";
    dc.bufferedAmountLowThreshold = LOW_WATER_MARK;

    dc.addEventListener("open", () => {
      this.connected = true;
      this.sendControl({ type: "hello", deviceName: navigator.userAgent.includes("Edg") ? "Edge 浏览器" : "Windows 浏览器" });
      this.cb.onChannelOpen?.();
      this.reportTransportType();
    });
    dc.addEventListener("close", () => {
      this.connected = false;
      this.cb.onStatus?.(false, "通道已关闭");
    });
    dc.addEventListener("message", (evt) => {
      if (typeof evt.data === "string") {
        this.handleControlMessage(evt.data);
      } else {
        this.handleBinaryChunk(evt.data);
      }
    });
  }

  async reportTransportType() {
    if (!this.pc?.getStats) return;
    try {
      const stats = await this.pc.getStats();
      let selectedPair = null;
      const candidates = new Map();
      stats.forEach((report) => {
        if (report.type === "candidate-pair" && report.state === "succeeded" && report.nominated) {
          selectedPair = report;
        }
        if (report.type === "local-candidate" || report.type === "remote-candidate") {
          candidates.set(report.id, report);
        }
      });
      if (!selectedPair) {
        this.cb.onStatus?.(true, "已连接 (WebRTC)");
        return;
      }
      const local = candidates.get(selectedPair.localCandidateId);
      const remote = candidates.get(selectedPair.remoteCandidateId);
      const isRelay = local?.candidateType === "relay" || remote?.candidateType === "relay";
      this.cb.onStatus?.(true, isRelay ? "已连接 · TURN 中继" : "已连接 · P2P 直连");
    } catch {
      this.cb.onStatus?.(true, "已连接 (WebRTC)");
    }
  }

  sendControl(obj) {
    if (this.dc?.readyState === "open") {
      this.dc.send(JSON.stringify(obj));
    }
  }

  sendMessage(content) {
    const msg = {
      id: makeTransferId(),
      direction: "PC_TO_PHONE",
      content,
      timestampMs: Date.now(),
    };
    this.sendControl({ type: "message", ...msg });
    this.cb.onEvent?.({ type: "message", message: msg });
  }

  async sendFile(file) {
    if (this.dc?.readyState !== "open") {
      throw new Error("P2P 通道尚未就绪");
    }
    const id = makeTransferId();
    const fileTag = fileTagFromId(id);
    const sha256 = await computeFileSha256(file).catch(() => null);
    this.cancelledIds.delete(id);

    const record = {
      id,
      direction: "PC_TO_PHONE",
      name: file.name,
      mimeType: file.type || "application/octet-stream",
      sizeBytes: file.size,
      sha256,
      status: "TRANSFERRING",
      transferredBytes: 0,
      speedBytesPerSec: 0,
      timestampMs: Date.now(),
    };
    this.cb.onEvent?.({ type: "file_added", file: record });
    this.sendControl({
      type: "file_offer",
      id,
      fileTag,
      name: record.name,
      mimeType: record.mimeType,
      sizeBytes: record.sizeBytes,
      sha256,
    });

    const startMs = performance.now();
    let offset = 0;
    let lastEmitMs = 0;

    while (offset < file.size) {
      if (this.cancelledIds.has(id) || this.dc?.readyState !== "open") {
        this.sendControl({ type: "file_cancel", id });
        this.cb.onEvent?.({ type: "cancelled", transferId: id, error: "已取消" });
        return;
      }
      if (this.dc.bufferedAmount > HIGH_WATER_MARK) {
        await this.waitBufferLow();
      }
      const end = Math.min(offset + CHUNK_SIZE, file.size);
      const chunk = new Uint8Array(await file.slice(offset, end).arrayBuffer());
      const frame = encodeChunkFrame(fileTag, offset, chunk);
      this.dc.send(frame);
      offset = end;

      const nowMs = performance.now();
      if (nowMs - lastEmitMs >= 120 || offset === file.size) {
        const speed = Math.round(offset / Math.max(0.05, (nowMs - startMs) / 1000));
        this.cb.onEvent?.({
          type: "progress",
          transferId: id,
          transferredBytes: offset,
          speedBytesPerSec: speed,
          status: "TRANSFERRING",
        });
        lastEmitMs = nowMs;
      }
    }

    this.sendControl({ type: "file_done", id, sizeBytes: offset, sha256 });
    this.cb.onEvent?.({
      type: "completed",
      transferId: id,
      file: { ...record, status: "COMPLETED", transferredBytes: offset, speedBytesPerSec: 0 },
    });
  }

  waitBufferLow() {
    return new Promise((resolve) => {
      if (!this.dc || this.dc.readyState !== "open" || this.dc.bufferedAmount <= LOW_WATER_MARK) {
        resolve();
        return;
      }
      const onLow = () => {
        this.dc?.removeEventListener("bufferedamountlow", onLow);
        resolve();
      };
      this.dc.addEventListener("bufferedamountlow", onLow);
    });
  }

  handleControlMessage(raw) {
    let msg;
    try { msg = JSON.parse(raw); } catch { return; }

    if (msg.type === "hello") {
      this.cb.onPeerHello?.(msg.deviceName || "Android 设备");
    } else if (msg.type === "message") {
      this.cb.onEvent?.({
        type: "message",
        message: {
          id: msg.id || makeTransferId(),
          direction: "PHONE_TO_PC",
          content: msg.content || "",
          timestampMs: msg.timestampMs || Date.now(),
        },
      });
    } else if (msg.type === "file_offer") {
      const fileTag = msg.fileTag || fileTagFromId(msg.id);
      const entry = {
        id: msg.id,
        fileTag,
        name: msg.name || "unnamed_file",
        mimeType: msg.mimeType || "application/octet-stream",
        sizeBytes: Number(msg.sizeBytes) || 0,
        expectedSha256: msg.sha256 || null,
        chunks: [],
        receivedBytes: 0,
        startMs: performance.now(),
        lastEmitMs: 0,
      };
      this.incomingByTag.set(fileTag, entry);
      this.cb.onEvent?.({
        type: "file_added",
        file: {
          id: entry.id,
          direction: "PHONE_TO_PC",
          name: entry.name,
          mimeType: entry.mimeType,
          sizeBytes: entry.sizeBytes,
          sha256: entry.expectedSha256,
          status: "TRANSFERRING",
          transferredBytes: 0,
          speedBytesPerSec: 0,
          timestampMs: Date.now(),
        },
      });
    } else if (msg.type === "file_done") {
      this.finalizeIncoming(msg.id, msg.sha256 || null);
    } else if (msg.type === "file_cancel") {
      this.cancelledIds.add(msg.id);
      for (const [tag, entry] of this.incomingByTag.entries()) {
        if (entry.id === msg.id) this.incomingByTag.delete(tag);
      }
      this.cb.onEvent?.({ type: "cancelled", transferId: msg.id, error: "对方已取消" });
    } else if (msg.type === "file_error") {
      this.cb.onEvent?.({ type: "failed", transferId: msg.id, error: msg.error || "传输失败" });
    }
  }

  handleBinaryChunk(arrayBuffer) {
    let decoded;
    try { decoded = decodeChunkFrame(arrayBuffer); } catch { return; }
    const entry = this.incomingByTag.get(decoded.fileTagHex);
    if (!entry) return;

    entry.chunks.push(decoded.payload);
    entry.receivedBytes += decoded.payload.byteLength;
    const nowMs = performance.now();
    if (nowMs - entry.lastEmitMs >= 120) {
      const speed = Math.round(entry.receivedBytes / Math.max(0.05, (nowMs - entry.startMs) / 1000));
      this.cb.onEvent?.({
        type: "progress",
        transferId: entry.id,
        transferredBytes: entry.receivedBytes,
        speedBytesPerSec: speed,
        status: "TRANSFERRING",
      });
      entry.lastEmitMs = nowMs;
    }
  }

  finalizeIncoming(id, remoteSha) {
    let matchedTag = null;
    let entry = null;
    for (const [tag, value] of this.incomingByTag.entries()) {
      if (value.id === id) {
        matchedTag = tag;
        entry = value;
        break;
      }
    }
    if (!entry) return;
    this.incomingByTag.delete(matchedTag);

    const blob = new Blob(entry.chunks, { type: entry.mimeType });
    const expected = (entry.expectedSha256 || remoteSha || "").trim().toLowerCase();
    const finish = (actualSha, ok) => {
      if (!ok) {
        this.cb.onEvent?.({ type: "failed", transferId: entry.id, error: "SHA-256 校验失败" });
        return;
      }
      const oldUrl = this.objectUrls.get(entry.id);
      if (oldUrl) URL.revokeObjectURL(oldUrl);
      const url = URL.createObjectURL(blob);
      this.objectUrls.set(entry.id, url);
      this.cb.onEvent?.({
        type: "completed",
        transferId: entry.id,
        file: {
          id: entry.id,
          direction: "PHONE_TO_PC",
          name: entry.name,
          mimeType: entry.mimeType,
          sizeBytes: entry.receivedBytes,
          sha256: actualSha || expected || null,
          downloadUrl: url,
          status: "COMPLETED",
          transferredBytes: entry.receivedBytes,
          speedBytesPerSec: 0,
          timestampMs: Date.now(),
        },
      });
    };

    if (blob.size <= 64 * 1024 * 1024) {
      blob.arrayBuffer().then((buf) => {
        const actual = sha256HexSync(new Uint8Array(buf));
        finish(actual, !expected || actual === expected);
      }).catch(() => finish(null, true));
    } else {
      finish(expected || null, true);
    }
  }

  getDownloadUrl(id) {
    return this.objectUrls.get(id) || null;
  }

  cancelTransfer(id) {
    this.cancelledIds.add(id);
    this.sendControl({ type: "file_cancel", id });
    for (const [tag, entry] of this.incomingByTag.entries()) {
      if (entry.id === id) this.incomingByTag.delete(tag);
    }
    this.cb.onEvent?.({ type: "cancelled", transferId: id, error: "已取消" });
  }

  disconnect() {
    this.stopHeartbeat();
    const prevWs = this.ws;
    this.ws = null;
    this.connected = false;
    this.dc?.close();
    this.pc?.close();
    prevWs?.close();
    this.dc = null;
    this.pc = null;
    this.room = "";
    this.boundMode = false;
    this.iceServers = [];
    this.incomingByTag.clear();
  }
}
