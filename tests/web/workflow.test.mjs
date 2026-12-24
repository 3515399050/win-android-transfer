import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const workflowDir = path.resolve(__dirname, "../../.github/workflows");

test("android CI workflow triggers releases on v* tags and uses upgraded actions", () => {
  const yml = fs.readFileSync(path.join(workflowDir, "android.yml"), "utf8");
  assert.ok(yml.includes("actions/checkout@v6"));
  assert.ok(yml.includes("actions/setup-node@v6"));
  assert.ok(yml.includes("actions/setup-java@v5"));
  assert.ok(yml.includes('tags: ["v*"]'));
  assert.ok(yml.includes("contents: write"));
  assert.ok(yml.includes("node --test tests/web/*.test.mjs"));
  assert.ok(yml.includes("gradle testDebugUnitTest assembleDebug"));
  assert.ok(yml.includes("startsWith(github.ref, 'refs/tags/v')"));
  assert.ok(yml.includes("softprops/action-gh-release@v2"));
  assert.ok(yml.includes("name: win-Android互传 ${{ github.ref_name }}"));
  assert.ok(yml.includes("generate_release_notes: true"));
  assert.ok(yml.includes("dist/*.apk"));
});

test("signaling CI workflow runs Go tests and publishes GHCR image", () => {
  const yml = fs.readFileSync(path.join(workflowDir, "signaling.yml"), "utf8");
  assert.ok(yml.includes("actions/setup-go@v6"));
  assert.ok(yml.includes("go test -race -v ./..."));
  assert.ok(yml.includes("packages: write"));
  assert.ok(yml.includes("signaling-server/Dockerfile"));
  assert.ok(yml.includes("win-android-signaling:latest"));
});

test("AndroidManifest allows cleartext ws:// signaling and optional camera QR scan", () => {
  const manifestPath = path.resolve(__dirname, "../../app/src/main/AndroidManifest.xml");
  const xml = fs.readFileSync(manifestPath, "utf8");
  assert.ok(xml.includes('android:usesCleartextTraffic="true"'));
  assert.ok(xml.includes('android:name="android.permission.CAMERA"'));
  assert.ok(xml.includes('android:name="android.hardware.camera.any" android:required="false"'));
});

test("docker-compose coturn template hardens peer IPs and avoids conflicting flags", () => {
  const composePath = path.resolve(__dirname, "../../signaling-server/docker-compose.yml");
  const yml = fs.readFileSync(composePath, "utf8");
  assert.ok(yml.includes("--use-auth-secret"));
  assert.ok(yml.includes("--denied-peer-ip=169.254.0.0-169.254.255.255"));
  assert.ok(yml.includes("--denied-peer-ip=127.0.0.0-127.255.255.255"));
  assert.equal(yml.includes("--no-loopback-peers"), false);
  assert.equal(yml.includes("--lt-cred-mech"), false);
});
