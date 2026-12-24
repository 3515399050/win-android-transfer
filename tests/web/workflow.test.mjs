import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const workflowPath = path.resolve(__dirname, "../../.github/workflows/android.yml");

test("android CI workflow triggers releases on v* tags with write permission", () => {
  const yml = fs.readFileSync(workflowPath, "utf8");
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
