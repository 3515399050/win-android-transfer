import { sha256HexSync } from "./helpers.js";

export const FRAME_HEADER_SIZE = 16;
export const CHUNK_SIZE = 16 * 1024;
export const HIGH_WATER_MARK = 1024 * 1024;
export const LOW_WATER_MARK = 256 * 1024;

const encoder = new TextEncoder();

export function fileTagFromId(fileId) {
  const hashHex = sha256HexSync(encoder.encode(String(fileId)));
  return hashHex.slice(0, 16);
}

export function encodeChunkFrame(fileTagHex, offset, chunkBytes) {
  if (!/^[0-9a-f]{16}$/i.test(fileTagHex)) {
    throw new Error(`Invalid fileTagHex: ${fileTagHex}`);
  }
  const safeOffset = Number(offset);
  if (!Number.isSafeInteger(safeOffset) || safeOffset < 0) {
    throw new Error(`Invalid offset: ${offset}`);
  }
  const payload = chunkBytes instanceof Uint8Array ? chunkBytes : new Uint8Array(chunkBytes);
  const frame = new Uint8Array(FRAME_HEADER_SIZE + payload.byteLength);
  for (let i = 0; i < 8; i += 1) {
    frame[i] = parseInt(fileTagHex.slice(i * 2, i * 2 + 2), 16);
  }
  const view = new DataView(frame.buffer, frame.byteOffset, frame.byteLength);
  const hi = Math.floor(safeOffset / 0x100000000);
  const lo = safeOffset >>> 0;
  view.setUint32(8, hi, false);
  view.setUint32(12, lo, false);
  frame.set(payload, FRAME_HEADER_SIZE);
  return frame;
}

export function decodeChunkFrame(buffer) {
  const bytes = buffer instanceof Uint8Array ? buffer : new Uint8Array(buffer);
  if (bytes.byteLength < FRAME_HEADER_SIZE) {
    throw new Error(`Chunk frame too short: ${bytes.byteLength}`);
  }
  let fileTagHex = "";
  for (let i = 0; i < 8; i += 1) {
    fileTagHex += bytes[i].toString(16).padStart(2, "0");
  }
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const hi = view.getUint32(8, false);
  const lo = view.getUint32(12, false);
  const offset = hi * 0x100000000 + lo;
  const payload = bytes.subarray(FRAME_HEADER_SIZE);
  return { fileTagHex, offset, payload };
}

export function extractRoomFromSearch(search) {
  if (!search) return null;
  const raw = new URLSearchParams(search).get("room") || "";
  const cleaned = raw.replace(/\D/g, "");
  return cleaned.length === 6 ? cleaned : null;
}

export function detectInitialMode(search, healthOk) {
  if (extractRoomFromSearch(search)) return "remote";
  const modeParam = new URLSearchParams(search || "").get("mode");
  if (modeParam === "remote") return "remote";
  if (modeParam === "lan") return "lan";
  return healthOk ? "remote" : "lan";
}

export function filterSafeHttpUrls(urls) {
  if (!Array.isArray(urls)) return [];
  const valid = [];
  for (const raw of urls) {
    if (typeof raw !== "string" || !raw.trim()) continue;
    try {
      const parsed = new URL(raw.trim());
      if (parsed.protocol === "http:" || parsed.protocol === "https:") {
        valid.push(parsed.toString());
      }
    } catch {
      // Ignore malformed URLs
    }
  }
  return valid;
}

export function isValidPairKey(key) {
  return typeof key === "string" && /^[A-Za-z0-9_-]{24,128}$/.test(key);
}

export function makePairKey() {
  if (globalThis.crypto?.getRandomValues) {
    const bytes = new Uint8Array(16);
    globalThis.crypto.getRandomValues(bytes);
    return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
  }
  return `${Date.now().toString(16)}${Math.random().toString(16).slice(2)}${Math.random().toString(16).slice(2)}`.slice(0, 32).padEnd(32, "0");
}
