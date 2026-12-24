import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import {
  FRAME_HEADER_SIZE,
  decodeChunkFrame,
  detectInitialMode,
  encodeChunkFrame,
  extractRoomFromSearch,
  fileTagFromId,
  filterSafeHttpUrls,
  isValidPairKey,
  makePairKey,
} from "../../app/src/main/assets/web/remote-protocol.js";

test("fileTagFromId matches SHA-256 first 8 bytes hex golden vector", () => {
  const expected = crypto.createHash("sha256").update("file-1", "utf8").digest("hex").slice(0, 16);
  assert.equal(fileTagFromId("file-1"), expected);
  assert.equal(expected.length, 16);
});

test("encodeChunkFrame and decodeChunkFrame round-trip including >4GB offset", () => {
  const tag = fileTagFromId("video-4k");
  const payload = new Uint8Array([0, 1, 2, 255, 128]);
  const bigOffset = 5_000_000_000;

  const frame = encodeChunkFrame(tag, bigOffset, payload);
  assert.equal(frame.byteLength, FRAME_HEADER_SIZE + payload.byteLength);

  const decoded = decodeChunkFrame(frame);
  assert.equal(decoded.fileTagHex, tag);
  assert.equal(decoded.offset, bigOffset);
  assert.deepEqual(Array.from(decoded.payload), Array.from(payload));
});

test("decodeChunkFrame rejects truncated header", () => {
  assert.throws(() => decodeChunkFrame(new Uint8Array(15)), /too short/);
});

test("extractRoomFromSearch and detectInitialMode resolve LAN vs remote", () => {
  assert.equal(extractRoomFromSearch("?room=123456"), "123456");
  assert.equal(extractRoomFromSearch("?room=123%20456"), "123456");
  assert.equal(extractRoomFromSearch("?room=12"), null);
  assert.equal(detectInitialMode("?room=123456", false), "remote");
  assert.equal(detectInitialMode("?mode=remote", false), "remote");
  assert.equal(detectInitialMode("?mode=lan", true), "lan");
  assert.equal(detectInitialMode("", true), "remote");
  assert.equal(detectInitialMode("", false), "lan");
});

test("filterSafeHttpUrls keeps only http/https URLs", () => {
  const input = [
    "http://192.168.1.5:8080/?token=abc",
    "https://example.com/?token=xyz",
    "javascript:alert(1)",
    "data:text/html,hi",
    "ftp://192.168.1.5/file",
    "not a url",
    42,
    "",
  ];
  assert.deepEqual(filterSafeHttpUrls(input), [
    "http://192.168.1.5:8080/?token=abc",
    "https://example.com/?token=xyz",
  ]);
  assert.deepEqual(filterSafeHttpUrls(null), []);
});

test("makePairKey and isValidPairKey produce valid persistent keys", () => {
  const k1 = makePairKey();
  const k2 = makePairKey();
  assert.equal(isValidPairKey(k1), true);
  assert.equal(isValidPairKey(k2), true);
  assert.notEqual(k1, k2);
  assert.equal(isValidPairKey("short"), false);
  assert.equal(isValidPairKey("bad key with spaces 1234567890"), false);
});
