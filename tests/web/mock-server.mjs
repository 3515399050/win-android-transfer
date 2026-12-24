import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
export const WEB_ROOT = path.resolve(__dirname, "../../app/src/main/assets/web");

const MIME_MAP = {
  ".html": "text/html; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".json": "application/json; charset=utf-8",
};

const RESERVED_WIN = /^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$/i;

export function sanitizeName(raw) {
  const base = String(raw || "").replaceAll("\\", "/").split("/").pop().trim();
  let cleaned = base.replace(/[\\/:*?"<>|\u0000-\u001F\u007F]/g, "_").trim().replace(/[. ]+$/, "");
  if (!cleaned || cleaned === "." || cleaned === "..") return "unnamed_file";
  const dot = cleaned.lastIndexOf(".");
  const stem = dot > 0 && dot < cleaned.length - 1 ? cleaned.slice(0, dot) : cleaned;
  const ext = dot > 0 && dot < cleaned.length - 1 ? cleaned.slice(dot) : "";
  cleaned = (RESERVED_WIN.test(stem) ? `_${stem}` : stem) + ext;
  return cleaned.slice(0, 180) || "unnamed_file";
}

export function dedupeName(raw, existingSet) {
  const safe = sanitizeName(raw);
  const lower = new Set(Array.from(existingSet, (s) => s.toLowerCase()));
  if (!lower.has(safe.toLowerCase())) return safe;
  const dot = safe.lastIndexOf(".");
  const stem = dot > 0 && dot < safe.length - 1 ? safe.slice(0, dot) : safe;
  const ext = dot > 0 && dot < safe.length - 1 ? safe.slice(dot) : "";
  let n = 1;
  while (lower.has(`${stem} (${n})${ext}`.toLowerCase())) n += 1;
  return `${stem} (${n})${ext}`;
}

export function createMockTransferServer({
  deviceName = "Mock-Android",
  pinCode = "123456",
  qrToken = "demo-qr-token",
  maxFailures = 5,
  lockoutMs = 15_000,
} = {}) {
  const sessions = new Set();
  const messages = [];
  const files = [];
  const savedBlobs = new Map();
  let failedAttempts = 0;
  let lockedUntil = 0;

  function parseCookies(header) {
    const out = {};
    for (const part of String(header || "").split(";")) {
      const idx = part.indexOf("=");
      if (idx > 0) out[part.slice(0, idx).trim()] = decodeURIComponent(part.slice(idx + 1).trim());
    }
    return out;
  }

  function isAuthed(req) {
    const cookies = parseCookies(req.headers.cookie);
    if (sessions.has(cookies.hc_session)) return true;
    const auth = req.headers.authorization || "";
    if (auth.startsWith("Bearer ")) return sessions.has(auth.slice(7).trim());
    return false;
  }

  function sendJson(res, status, data, extraHeaders = {}) {
    res.writeHead(status, {
      "Content-Type": "application/json; charset=utf-8",
      "X-Content-Type-Options": "nosniff",
      ...extraHeaders,
    });
    res.end(JSON.stringify(data));
  }

  function readBody(req) {
    return new Promise((resolve, reject) => {
      const chunks = [];
      req.on("data", (c) => chunks.push(c));
      req.on("end", () => resolve(Buffer.concat(chunks)));
      req.on("error", reject);
    });
  }

  function seedOutgoingFile(name, content, mimeType = "application/octet-stream") {
    const buf = Buffer.isBuffer(content) ? content : Buffer.from(content, "utf8");
    const id = crypto.randomUUID();
    const record = {
      id,
      direction: "PHONE_TO_PC",
      name: sanitizeName(name),
      mimeType,
      sizeBytes: buf.length,
      sha256: crypto.createHash("sha256").update(buf).digest("hex"),
      status: "QUEUED",
      transferredBytes: 0,
      speedBytesPerSec: 0,
      timestampMs: Date.now(),
    };
    files.push(record);
    savedBlobs.set(id, buf);
    return record;
  }

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url || "/", "http://127.0.0.1");
    const pathname = url.pathname;

    if (req.method === "GET" && ["/", "/styles.css", "/app.js", "/helpers.js", "/remote.js", "/remote-protocol.js"].includes(pathname)) {
      const fileName = pathname === "/" ? "index.html" : pathname.slice(1);
      const filePath = path.join(WEB_ROOT, fileName);
      if (!fs.existsSync(filePath)) return sendJson(res, 404, { error: "资源不存在" });
      const ext = path.extname(fileName);
      res.writeHead(200, {
        "Content-Type": MIME_MAP[ext] || "application/octet-stream",
        "X-Content-Type-Options": "nosniff",
        "Cache-Control": "no-cache",
      });
      res.end(fs.readFileSync(filePath));
      return;
    }

    if (req.method === "OPTIONS" && pathname === "/api/ping") {
      res.writeHead(204, {
        "Access-Control-Allow-Origin": "*",
        "Access-Control-Allow-Methods": "GET, OPTIONS",
        "Access-Control-Allow-Headers": "Content-Type",
        "Access-Control-Allow-Private-Network": "true",
      });
      res.end();
      return;
    }

    if (req.method === "GET" && pathname === "/api/ping") {
      return sendJson(
        res,
        200,
        { ok: true, deviceName },
        {
          "Access-Control-Allow-Origin": "*",
          "Access-Control-Allow-Methods": "GET, OPTIONS",
          "Access-Control-Allow-Headers": "Content-Type",
          "Access-Control-Allow-Private-Network": "true",
          "Cache-Control": "no-cache",
        },
      );
    }

    if (req.method === "POST" && pathname === "/api/pair") {
      if (Date.now() < lockedUntil) {
        const retryAfterSec = Math.ceil((lockedUntil - Date.now()) / 1000);
        return sendJson(res, 429, { error: "尝试次数过多", retryAfterSec });
      }
      const raw = await readBody(req);
      let body = {};
      try { body = JSON.parse(raw.toString("utf8")); } catch { return sendJson(res, 400, { error: "格式错误" }); }
      const ok = (body.token && body.token === qrToken) || (body.code && body.code === pinCode);
      if (!ok) {
        failedAttempts += 1;
        if (failedAttempts >= maxFailures) {
          failedAttempts = 0;
          lockedUntil = Date.now() + lockoutMs;
          return sendJson(res, 429, { error: "尝试次数过多", retryAfterSec: Math.ceil(lockoutMs / 1000) });
        }
        return sendJson(res, 401, { error: "配对码或令牌无效" });
      }
      failedAttempts = 0;
      const sessionToken = crypto.randomBytes(24).toString("base64url");
      sessions.add(sessionToken);
      return sendJson(
        res,
        200,
        { sessionToken, deviceName },
        { "Set-Cookie": `hc_session=${sessionToken}; Max-Age=2592000; Path=/; HttpOnly; SameSite=Strict` },
      );
    }

    if (!isAuthed(req)) {
      return sendJson(res, 401, { error: "未配对或会话已过期" });
    }

    if (req.method === "GET" && pathname === "/api/state") {
      return sendJson(res, 200, { deviceName, messages, files });
    }

    if (req.method === "POST" && pathname === "/api/messages") {
      const body = JSON.parse((await readBody(req)).toString("utf8") || "{}");
      const content = String(body.content || "").trim();
      if (!content) return sendJson(res, 400, { error: "消息内容不能为空" });
      const msg = { id: crypto.randomUUID(), direction: "PC_TO_PHONE", content, timestampMs: Date.now() };
      messages.push(msg);
      return sendJson(res, 201, msg);
    }

    if (req.method === "POST" && pathname === "/api/files/upload") {
      const rawHeader = String(req.headers["x-file-name"] || "unnamed_file").replaceAll("+", "%2B");
      const desired = decodeURIComponent(rawHeader);
      const existing = files.filter((f) => f.direction === "PC_TO_PHONE").map((f) => f.name);
      const finalName = dedupeName(desired, existing);
      const id = String(req.headers["x-transfer-id"] || crypto.randomUUID());
      const expectedSha = String(req.headers["x-sha256"] || "").trim().toLowerCase();
      const buf = await readBody(req);
      const actualSha = crypto.createHash("sha256").update(buf).digest("hex");
      if (expectedSha && expectedSha !== actualSha) {
        return sendJson(res, 422, { error: "SHA-256 校验失败" });
      }
      const record = {
        id,
        direction: "PC_TO_PHONE",
        name: finalName,
        mimeType: req.headers["x-mime-type"] || "application/octet-stream",
        sizeBytes: buf.length,
        sha256: actualSha,
        status: "COMPLETED",
        transferredBytes: buf.length,
        speedBytesPerSec: 0,
        timestampMs: Date.now(),
      };
      files.push(record);
      savedBlobs.set(id, buf);
      return sendJson(res, 201, record);
    }

    const dlMatch = pathname.match(/^\/api\/files\/([^/]+)\/download$/);
    if (req.method === "GET" && dlMatch) {
      const id = decodeURIComponent(dlMatch[1]);
      const record = files.find((f) => f.id === id);
      const blob = savedBlobs.get(id);
      if (!record || !blob) return sendJson(res, 404, { error: "文件不存在" });
      record.status = "COMPLETED";
      record.transferredBytes = blob.length;
      const encoded = encodeURIComponent(record.name);
      res.writeHead(200, {
        "Content-Type": record.mimeType,
        "Content-Length": String(blob.length),
        "Content-Disposition": `attachment; filename="download"; filename*=UTF-8''${encoded}`,
        "X-Sha256": record.sha256 || "",
        "X-Content-Type-Options": "nosniff",
      });
      res.end(blob);
      return;
    }

    const cancelMatch = pathname.match(/^\/api\/transfers\/([^/]+)$/);
    if (req.method === "DELETE" && cancelMatch) {
      const id = decodeURIComponent(cancelMatch[1]);
      const record = files.find((f) => f.id === id);
      if (!record) return sendJson(res, 404, { error: "未找到任务" });
      record.status = "CANCELLED";
      return sendJson(res, 200, { cancelled: true });
    }

    sendJson(res, 404, { error: "Not Found" });
  });

  return { server, seedOutgoingFile, getState: () => ({ messages, files, savedBlobs }) };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const port = Number(process.env.PORT || 8080);
  const { server, seedOutgoingFile } = createMockTransferServer();
  seedOutgoingFile("示例文件.txt", "你好，这是来自模拟手机端的测试文件。");
  server.listen(port, "127.0.0.1", () => {
    console.log(`Mock server running at http://127.0.0.1:${port}  PIN: 123456`);
  });
}
