import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { execFile } from "node:child_process";
import { mkdtemp, readFile, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import { parseBinaryTargets, validateTargets, verifyArchives } from "./verify-ios-deps.mjs";

const releases = "https://github.com/openblau/flashpaper/releases/download/";
const tag = "ios-deps-firebase-1.2.3-nearby-abcdef0";
const zip = name => Buffer.concat([Buffer.from("PK\x03\x04", "binary"), Buffer.from("synthetic " + name)]);
const sha = bytes => createHash("sha256").update(bytes).digest("hex");

function manifest(targets) {
  return `let package = Package(name: "Synthetic", targets: [\n${targets.map(({ name, url, checksum }) =>
    `    .binaryTarget(\n      name: "${name}",\n      url: "${url}",\n      checksum: "${checksum}"\n    ),`).join("\n")}\n])\n`;
}

function synthetic(names = ["Alpha", "Beta"], release = tag) {
  return names.map(name => ({ name, url: `${releases}${release}/${name}.xcframework.zip`, checksum: sha(zip(name)) }));
}

const served = assets => async url => {
  if (!assets.has(url)) throw new Error("HTTP 404");
  return assets.get(url);
};

test("the checked-in package pins every binary target to one release with SHA-256 checksums", async () => {
  const source = await readFile(new URL("../Packages/FlashpaperDeps/Package.swift", import.meta.url), "utf8");
  const targets = parseBinaryTargets(source);
  assert.equal(targets.length, (source.match(/\.binaryTarget\s*\(/g) ?? []).length);
  assert.ok(targets.some(target => target.name === "NearbyCoreAdapter"));
  assert.match(validateTargets(targets), /^ios-deps-firebase-[\d.]+-nearby-[0-9a-f]{7}$/);
  const { stdout } = await promisify(execFile)(process.execPath,
    [fileURLToPath(new URL("./verify-ios-deps.mjs", import.meta.url)), "--offline"]);
  assert.match(stdout, new RegExp(`^${targets.length} binary targets reference ios-deps-`));
});

test("parsing round-trips synthetic targets and rejects inconsistent references", () => {
  const targets = synthetic();
  assert.deepEqual(parseBinaryTargets(manifest(targets)), targets);
  assert.equal(validateTargets(targets), tag);
  const bad = [
    [[], /No binaryTarget/],
    [[...targets, synthetic(["Gamma"], "ios-deps-firebase-1.2.4-nearby-abcdef0")[0]], /mix release tags/],
    [[{ ...targets[0], checksum: "abc" }], /not a SHA-256/],
    [[{ ...targets[0], url: "https://example.invalid/Alpha.xcframework.zip" }], /not a Flashpaper release asset/],
    [[{ ...targets[0], url: targets[1].url }], /does not match the target name/],
    [[{ ...targets[0], url: `${releases}latest/Alpha.xcframework.zip` }], /unexpected release tag/],
    [[targets[0], targets[0]], /Duplicate/],
    [[{ name: "Alpha", url: targets[0].url }], /Incomplete/],
  ];
  for (const [input, error] of bad) assert.throws(() => validateTargets(input), error);
});

test("archives must exist, be ZIPs, and hash to the pinned checksum", async () => {
  const targets = synthetic();
  const assets = new Map(targets.map(({ name, url }) => [url, zip(name)]));
  await verifyArchives(targets, served(assets));

  const replaced = new Map(assets).set(targets[1].url, zip("Replaced"));
  await assert.rejects(verifyArchives(targets, served(replaced)), /Beta: checksum [0-9a-f]{64} does not match/);
  const deleted = new Map(assets);
  deleted.delete(targets[0].url);
  await assert.rejects(verifyArchives(targets, served(deleted)), /Alpha: HTTP 404/);
  const html = new Map(assets).set(targets[0].url, Buffer.from("<html>"));
  await assert.rejects(verifyArchives(targets, served(html)), /Alpha: not a ZIP archive/);
});

test("the command fails when Package.swift references a mixed or malformed release", async () => {
  const dir = await mkdtemp(join(tmpdir(), "ios-deps-"));
  const path = join(dir, "Package.swift");
  await writeFile(path, manifest([...synthetic(["Alpha"]), ...synthetic(["Beta"], "ios-deps-firebase-9.9.9-nearby-0000000")]));
  const run = promisify(execFile)(process.execPath,
    [fileURLToPath(new URL("./verify-ios-deps.mjs", import.meta.url)), "--offline", path]);
  await assert.rejects(run, error => error.code === 1 && /mix release tags/.test(error.stderr));
});
