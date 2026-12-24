import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { createMockTransferServer, WEB_ROOT } from "./mock-server.mjs";

async function startServer(opts) {
  const ctx = createMockTransferServer(opts);
  await new Promise((resolve) => ctx.server.listen(0, "127.0.0.1", resolve));
  const { port } = ctx.server.address();
  return { ...ctx, baseUrl: `http://127.0.0.1:${port}` };
}

test("web assets obey baseline HTML/CSS/security checks", () => {
  const html = fs.readFileSync(path.join(WEB_ROOT, "index.html"), "utf8");
  const css = fs.readFileSync(path.join(WEB_ROOT, "styles.css"), "utf8");
  const appJs = fs.readFileSync(path.join(WEB_ROOT, "app.js"), "utf8");

  assert.ok(html.includes('<meta name="color-scheme" content="light dark">'));
  assert.ok(html.includes("<title>win-Android互传</title>"));
  assert.equal((html.match(/<h1>/g) || []).length, 1);
  assert.equal(/\son[a-z]+\s*=/i.test(html), false);
  assert.equal(appJs.includes("innerHTML"), false);
  assert.equal(appJs.includes("randomUUID"), false);
  assert.ok(appJs.includes("computeFastFileSha256"));
  assert.ok(html.includes('id="pc-qr-panel"'));
  assert.ok(html.includes('id="pc-qr-img"'));
  assert.ok(html.includes('id="lan-direct-link"'));
  assert.ok(html.includes('id="use-webrtc-btn"'));
  assert.ok(html.includes('rel="modulepreload" href="/helpers.js"'));
  assert.ok(html.includes('rel="modulepreload" href="/remote.js"'));
  assert.ok(appJs.includes('meta[name="hc-mode"]'));
  assert.ok(appJs.includes("onHostDisconnected"));
  assert.ok(appJs.includes("startBoundHost"));
  assert.ok(html.includes('id="toggle-qr-btn"'));
  assert.ok(html.includes('id="unbind-btn"'));
  assert.ok(css.includes(".qr-frame.expired img"));
  const remoteJs = fs.readFileSync(path.join(WEB_ROOT, "remote.js"), "utf8");
  assert.ok(remoteJs.includes("startHeartbeat"));
  assert.ok(remoteJs.includes("joinBound"));
  assert.ok(css.includes("color-scheme: light dark"));
  assert.ok(css.includes("prefers-reduced-motion"));
});

test("static assets, auth lockout, messages, upload, download, and cancel work end-to-end", async () => {
  const { server, baseUrl, seedOutgoingFile, getState } = await startServer({
    pinCode: "654321",
    qrToken: "tok-999",
    maxFailures: 3,
    lockoutMs: 5_000,
  });

  try {
    for (const p of ["/", "/styles.css", "/helpers.js", "/remote-protocol.js", "/remote.js", "/app.js"]) {
      const r = await fetch(`${baseUrl}${p}`);
      assert.equal(r.status, 200);
      assert.equal(r.headers.get("x-content-type-options"), "nosniff");
    }

    assert.equal((await fetch(`${baseUrl}/api/state`)).status, 401);

    const pingOpt = await fetch(`${baseUrl}/api/ping`, { method: "OPTIONS" });
    assert.equal(pingOpt.status, 204);
    assert.equal(pingOpt.headers.get("access-control-allow-private-network"), "true");

    const pingRes = await fetch(`${baseUrl}/api/ping`);
    assert.equal(pingRes.status, 200);
    assert.equal(pingRes.headers.get("access-control-allow-origin"), "*");
    assert.equal(pingRes.headers.get("access-control-allow-private-network"), "true");
    assert.equal((await pingRes.json()).ok, true);

    // Trigger lockout after 3 bad attempts
    assert.equal((await fetch(`${baseUrl}/api/pair`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ code: "000000" }),
    })).status, 401);
    assert.equal((await fetch(`${baseUrl}/api/pair`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ code: "111111" }),
    })).status, 401);
    assert.equal((await fetch(`${baseUrl}/api/pair`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ code: "222222" }),
    })).status, 429);

    // Separate unlocked server instance for full transfer contract checks
    const live = await startServer({ pinCode: "135790", qrToken: "qr-ok" });
    try {
      const pairRes = await fetch(`${live.baseUrl}/api/pair`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ token: "qr-ok" }),
      });
      assert.equal(pairRes.status, 200);
      const setCookie = pairRes.headers.get("set-cookie") || "";
      assert.ok(setCookie.includes("HttpOnly"));
      assert.ok(setCookie.includes("SameSite=Strict"));
      assert.ok(/max-age=2592000/i.test(setCookie));
      const cookie = setCookie.split(";")[0];

      // Send text message
      assert.equal((await fetch(`${live.baseUrl}/api/messages`, {
        method: "POST",
        headers: { Cookie: cookie, "Content-Type": "application/json" },
        body: JSON.stringify({ content: "   " }),
      })).status, 400);

      const msgRes = await fetch(`${live.baseUrl}/api/messages`, {
        method: "POST",
        headers: { Cookie: cookie, "Content-Type": "application/json" },
        body: JSON.stringify({ content: "测试链接 https://example.com" }),
      });
      assert.equal(msgRes.status, 201);

      // Upload with path traversal, spaces, plus sign, Chinese chars, and valid SHA-256
      const payload = Buffer.from("互传内容 payload", "utf8");
      const sha = crypto.createHash("sha256").update(payload).digest("hex");
      const nameHeader = encodeURIComponent("../../笔记 a+b.txt");
      const up1 = await fetch(`${live.baseUrl}/api/files/upload`, {
        method: "POST",
        headers: {
          Cookie: cookie,
          "X-File-Name": nameHeader,
          "X-Sha256": sha,
          "X-Transfer-Id": "u1",
        },
        body: payload,
      });
      assert.equal(up1.status, 201);
      assert.equal((await up1.json()).name, "笔记 a+b.txt");

      // Duplicate upload auto-renames
      const up2 = await fetch(`${live.baseUrl}/api/files/upload`, {
        method: "POST",
        headers: { Cookie: cookie, "X-File-Name": nameHeader },
        body: payload,
      });
      assert.equal(up2.status, 201);
      assert.equal((await up2.json()).name, "笔记 a+b (1).txt");

      // Empty file upload
      const upEmpty = await fetch(`${live.baseUrl}/api/files/upload`, {
        method: "POST",
        headers: { Cookie: cookie, "X-File-Name": "empty.bin" },
        body: Buffer.alloc(0),
      });
      assert.equal(upEmpty.status, 201);
      assert.equal((await upEmpty.json()).sizeBytes, 0);

      // Bad SHA-256 rejected
      const upBad = await fetch(`${live.baseUrl}/api/files/upload`, {
        method: "POST",
        headers: { Cookie: cookie, "X-File-Name": "corrupt.bin", "X-Sha256": "0000" },
        body: payload,
      });
      assert.equal(upBad.status, 422);

      // Outgoing download
      const outgoing = live.seedOutgoingFile("手机照片.jpg", Buffer.from([1, 2, 3, 4]), "image/jpeg");
      const dl = await fetch(`${live.baseUrl}/api/files/${outgoing.id}/download`, {
        headers: { Cookie: cookie },
      });
      assert.equal(dl.status, 200);
      assert.equal(dl.headers.get("x-sha256"), outgoing.sha256);
      assert.ok((dl.headers.get("content-disposition") || "").includes("filename*=UTF-8''"));
      assert.deepEqual(Buffer.from(await dl.arrayBuffer()), Buffer.from([1, 2, 3, 4]));

      // Cancel endpoints
      assert.equal((await fetch(`${live.baseUrl}/api/transfers/missing`, {
        method: "DELETE",
        headers: { Cookie: cookie },
      })).status, 404);
      assert.equal((await fetch(`${live.baseUrl}/api/transfers/${outgoing.id}`, {
        method: "DELETE",
        headers: { Cookie: cookie },
      })).status, 200);

      const snap = await (await fetch(`${live.baseUrl}/api/state`, { headers: { Cookie: cookie } })).json();
      assert.equal(snap.messages.length, 1);
      assert.equal(snap.files.length, 4);
    } finally {
      live.server.close();
    }

    assert.equal(getState().files.length, 0);
    assert.ok(seedOutgoingFile);
  } finally {
    server.close();
  }
});
