export function formatBytes(bytes) {
  if (!Number.isFinite(bytes) || bytes <= 0) return "0 B";
  const units = ["B", "KB", "MB", "GB", "TB"];
  let value = bytes;
  let idx = 0;
  while (value >= 1024 && idx < units.length - 1) {
    value /= 1024;
    idx += 1;
  }
  return idx === 0 ? `${Math.round(value)} B` : `${value.toFixed(1)} ${units[idx]}`;
}

export function formatSpeed(bytesPerSec) {
  if (!Number.isFinite(bytesPerSec) || bytesPerSec <= 0) return "";
  return `${formatBytes(bytesPerSec)}/s`;
}

export function extractTokenFromSearch(search) {
  if (!search) return null;
  const params = new URLSearchParams(search);
  const token = params.get("token");
  return token && token.trim().length > 0 ? token.trim() : null;
}

export function statusText(status) {
  switch (status) {
    case "QUEUED": return "待下载";
    case "TRANSFERRING": return "传输中";
    case "COMPLETED": return "已完成";
    case "FAILED": return "失败";
    case "CANCELLED": return "已取消";
    default: return status || "";
  }
}

export function directionText(direction) {
  return direction === "PC_TO_PHONE" ? "电脑 → 手机" : "手机 → 电脑";
}

export function applyWsEvent(state, event) {
  if (!event || !event.type) return state;
  if (event.type === "cleared") {
    return { ...state, messages: [], files: [] };
  }
  if (event.type === "message" && event.message) {
    const exists = state.messages.some((m) => m.id === event.message.id);
    return exists ? state : { ...state, messages: [...state.messages, event.message] };
  }
  if (event.type === "file_added" && event.file) {
    const idx = state.files.findIndex((f) => f.id === event.file.id);
    if (idx >= 0) {
      const next = state.files.slice();
      next[idx] = event.file;
      return { ...state, files: next };
    }
    return { ...state, files: [...state.files, event.file] };
  }
  if (event.type === "progress" && event.transferId) {
    const next = state.files.map((f) => {
      if (f.id !== event.transferId) return f;
      if (f.status === "CANCELLED" || f.status === "FAILED") return f;
      return {
        ...f,
        status: event.status || "TRANSFERRING",
        transferredBytes: event.transferredBytes ?? f.transferredBytes,
        speedBytesPerSec: event.speedBytesPerSec ?? f.speedBytesPerSec,
      };
    });
    return { ...state, files: next };
  }
  if ((event.type === "completed" || event.type === "failed" || event.type === "cancelled") && event.transferId) {
    const next = state.files.map((f) => {
      if (f.id !== event.transferId) return f;
      if (event.file) return event.file;
      return {
        ...f,
        status: event.status || (event.type === "completed" ? "COMPLETED" : event.type === "cancelled" ? "CANCELLED" : "FAILED"),
        sha256: event.sha256 ?? f.sha256,
        speedBytesPerSec: 0,
        error: event.error ?? null,
      };
    });
    return { ...state, files: next };
  }
  return state;
}

const SHA256_K = new Uint32Array([
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
  0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
  0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
  0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
  0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
  0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
]);

export function sha256HexSync(bytes) {
  const data = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  const bitLen = data.length * 8;
  const paddedLen = Math.ceil((data.length + 9) / 64) * 64;
  const padded = new Uint8Array(paddedLen);
  padded.set(data);
  padded[data.length] = 0x80;
  const view = new DataView(padded.buffer);
  view.setUint32(paddedLen - 8, Math.floor(bitLen / 0x100000000), false);
  view.setUint32(paddedLen - 4, bitLen >>> 0, false);

  let h0 = 0x6a09e667;
  let h1 = 0xbb67ae85;
  let h2 = 0x3c6ef372;
  let h3 = 0xa54ff53a;
  let h4 = 0x510e527f;
  let h5 = 0x9b05688c;
  let h6 = 0x1f83d9ab;
  let h7 = 0x5be0cd19;
  const w = new Uint32Array(64);

  for (let offset = 0; offset < paddedLen; offset += 64) {
    for (let i = 0; i < 16; i += 1) {
      w[i] = view.getUint32(offset + i * 4, false);
    }
    for (let i = 16; i < 64; i += 1) {
      const s0 = ror(w[i - 15], 7) ^ ror(w[i - 15], 18) ^ (w[i - 15] >>> 3);
      const s1 = ror(w[i - 2], 17) ^ ror(w[i - 2], 19) ^ (w[i - 2] >>> 10);
      w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
    }

    let a = h0, b = h1, c = h2, d = h3, e = h4, f = h5, g = h6, h = h7;
    for (let i = 0; i < 64; i += 1) {
      const s1 = ror(e, 6) ^ ror(e, 11) ^ ror(e, 25);
      const ch = (e & f) ^ (~e & g);
      const temp1 = (h + s1 + ch + SHA256_K[i] + w[i]) >>> 0;
      const s0 = ror(a, 2) ^ ror(a, 13) ^ ror(a, 22);
      const maj = (a & b) ^ (a & c) ^ (b & c);
      const temp2 = (s0 + maj) >>> 0;
      h = g; g = f; f = e; e = (d + temp1) >>> 0;
      d = c; c = b; b = a; a = (temp1 + temp2) >>> 0;
    }
    h0 = (h0 + a) >>> 0; h1 = (h1 + b) >>> 0; h2 = (h2 + c) >>> 0; h3 = (h3 + d) >>> 0;
    h4 = (h4 + e) >>> 0; h5 = (h5 + f) >>> 0; h6 = (h6 + g) >>> 0; h7 = (h7 + h) >>> 0;
  }

  return [h0, h1, h2, h3, h4, h5, h6, h7]
    .map((v) => v.toString(16).padStart(8, "0"))
    .join("");
}

function ror(value, bits) {
  return (value >>> bits) | (value << (32 - bits));
}

export async function computeFileSha256(file, maxBytes = 64 * 1024 * 1024) {
  if (!file || file.size > maxBytes) return null;
  const buffer = await file.arrayBuffer();
  if (globalThis.crypto?.subtle?.digest) {
    const hash = await globalThis.crypto.subtle.digest("SHA-256", buffer);
    return Array.from(new Uint8Array(hash))
      .map((b) => b.toString(16).padStart(2, "0"))
      .join("");
  }
  return sha256HexSync(new Uint8Array(buffer));
}

export async function computeFastFileSha256(file, maxBytes = 64 * 1024 * 1024) {
  if (!file || file.size > maxBytes || !globalThis.crypto?.subtle?.digest) {
    return null;
  }
  return computeFileSha256(file, maxBytes);
}

export function makeTransferId() {
  if (globalThis.crypto?.getRandomValues) {
    const bytes = new Uint8Array(12);
    globalThis.crypto.getRandomValues(bytes);
    return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
  }
  return `t-${Date.now()}-${Math.random().toString(16).slice(2, 10)}`;
}

