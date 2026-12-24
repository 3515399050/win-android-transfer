import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import {
  applyWsEvent,
  computeFastFileSha256,
  computeFileSha256,
  directionText,
  extractTokenFromSearch,
  formatBytes,
  formatSpeed,
  makeTransferId,
  sha256HexSync,
  statusText,
} from "../../app/src/main/assets/web/helpers.js";

test("formatBytes and formatSpeed handle boundaries", () => {
  assert.equal(formatBytes(0), "0 B");
  assert.equal(formatBytes(-5), "0 B");
  assert.equal(formatBytes(512), "512 B");
  assert.equal(formatBytes(1024), "1.0 KB");
  assert.equal(formatBytes(2.5 * 1024 * 1024), "2.5 MB");
  assert.equal(formatSpeed(0), "");
  assert.equal(formatSpeed(2048), "2.0 KB/s");
});

test("extractTokenFromSearch parses token safely", () => {
  assert.equal(extractTokenFromSearch("?token=abc_123"), "abc_123");
  assert.equal(extractTokenFromSearch("?foo=1&token=xyz"), "xyz");
  assert.equal(extractTokenFromSearch("?token=   "), null);
  assert.equal(extractTokenFromSearch(""), null);
});

test("directionText and statusText return Chinese labels", () => {
  assert.equal(directionText("PC_TO_PHONE"), "电脑 → 手机");
  assert.equal(directionText("PHONE_TO_PC"), "手机 → 电脑");
  assert.equal(statusText("QUEUED"), "待下载");
  assert.equal(statusText("COMPLETED"), "已完成");
  assert.equal(statusText("CANCELLED"), "已取消");
});

test("applyWsEvent manages messages, files, progress, terminal states, and clear", () => {
  let state = { deviceName: "Phone", messages: [], files: [] };

  const msg = { id: "m1", direction: "PHONE_TO_PC", content: "hi" };
  state = applyWsEvent(state, { type: "message", message: msg });
  state = applyWsEvent(state, { type: "message", message: msg });
  assert.equal(state.messages.length, 1);

  const f1 = { id: "f1", direction: "PC_TO_PHONE", name: "a.txt", sizeBytes: 100, status: "TRANSFERRING", transferredBytes: 0, speedBytesPerSec: 0 };
  state = applyWsEvent(state, { type: "file_added", file: f1 });
  state = applyWsEvent(state, { type: "file_added", file: { ...f1, name: "a (1).txt" } });
  assert.equal(state.files.length, 1);
  assert.equal(state.files[0].name, "a (1).txt");

  state = applyWsEvent(state, { type: "progress", transferId: "f1", transferredBytes: 50, speedBytesPerSec: 100 });
  assert.equal(state.files[0].transferredBytes, 50);

  state = applyWsEvent(state, { type: "cancelled", transferId: "f1", error: "已取消" });
  state = applyWsEvent(state, { type: "progress", transferId: "f1", transferredBytes: 90, speedBytesPerSec: 200 });
  assert.equal(state.files[0].status, "CANCELLED");
  assert.equal(state.files[0].transferredBytes, 50);

  state = applyWsEvent(state, { type: "cleared" });
  assert.equal(state.messages.length, 0);
  assert.equal(state.files.length, 0);
});

test("sha256HexSync matches node:crypto across empty, UTF-8, and multi-block data", () => {
  const cases = [
    Buffer.alloc(0),
    Buffer.from("abc", "utf8"),
    Buffer.from("win-Android互传-测试数据", "utf8"),
    crypto.randomBytes(5000),
  ];
  for (const buf of cases) {
    const expected = crypto.createHash("sha256").update(buf).digest("hex");
    assert.equal(sha256HexSync(buf), expected);
  }
});

test("computeFileSha256 skips oversized files and hashes normal files", async () => {
  const buf = Buffer.from("stream-check", "utf8");
  const expected = crypto.createHash("sha256").update(buf).digest("hex");
  const fakeFile = { size: buf.length, arrayBuffer: async () => buf };
  assert.equal(await computeFileSha256(fakeFile, 1024), expected);
  assert.equal(await computeFileSha256({ size: 2048, arrayBuffer: async () => buf }, 1024), null);
});

test("computeFastFileSha256 skips hashing when crypto.subtle is unavailable", async () => {
  const buf = Buffer.from("fast-check", "utf8");
  const expected = crypto.createHash("sha256").update(buf).digest("hex");
  const fakeFile = { size: buf.length, arrayBuffer: async () => buf };
  assert.equal(await computeFastFileSha256(fakeFile, 1024), expected);

  const originalCrypto = globalThis.crypto;
  Object.defineProperty(globalThis, "crypto", { value: undefined, configurable: true });
  try {
    assert.equal(await computeFastFileSha256(fakeFile, 1024), null);
  } finally {
    Object.defineProperty(globalThis, "crypto", { value: originalCrypto, configurable: true });
  }
});

test("makeTransferId produces unique non-empty ids", () => {
  const a = makeTransferId();
  const b = makeTransferId();
  assert.ok(a.length >= 8);
  assert.notEqual(a, b);
});
