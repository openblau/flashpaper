#!/usr/bin/env node
// Verify that every prebuilt XCFramework referenced by FlashpaperDeps comes from one
// published release and that each archive still matches its pinned SwiftPM checksum.
//
//   node apple/scripts/verify-ios-deps.mjs            # parse and download every archive
//   node apple/scripts/verify-ios-deps.mjs --offline  # parse and validate references only
import { createHash } from "node:crypto";
import { realpathSync } from "node:fs";
import { readFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";

const RELEASES = "https://github.com/openblau/flashpaper/releases/download/";
const TAG = /^ios-deps-firebase-\d+\.\d+\.\d+-nearby-[0-9a-f]{7}$/;

export function parseBinaryTargets(manifest) {
  const targets = [];
  for (const [block] of manifest.matchAll(/\.binaryTarget\s*\([\s\S]*?\)/g)) {
    const field = key => block.match(new RegExp(`\\b${key}:\\s*"([^"]*)"`))?.[1];
    targets.push({ name: field("name"), url: field("url"), checksum: field("checksum") });
  }
  return targets;
}

// Returns the single release tag every target uses. Throws on any inconsistent reference.
export function validateTargets(targets) {
  if (targets.length === 0) throw new Error("No binaryTarget entries found");
  const tags = new Set();
  const names = new Set();
  for (const { name, url, checksum } of targets) {
    if (!name || !url || !checksum) throw new Error(`Incomplete binaryTarget ${name ?? "(unnamed)"}`);
    if (names.has(name)) throw new Error(`Duplicate binaryTarget ${name}`);
    names.add(name);
    if (!/^[0-9a-f]{64}$/.test(checksum)) throw new Error(`${name}: checksum is not a SHA-256 hex digest`);
    if (!url.startsWith(RELEASES)) throw new Error(`${name}: ${url} is not a Flashpaper release asset`);
    const [tag, file, ...rest] = url.slice(RELEASES.length).split("/");
    if (rest.length || !TAG.test(tag)) throw new Error(`${name}: unexpected release tag in ${url}`);
    if (file !== `${name}.xcframework.zip`) throw new Error(`${name}: asset ${file} does not match the target name`);
    tags.add(tag);
  }
  if (tags.size !== 1) throw new Error(`binaryTargets mix release tags: ${[...tags].sort().join(", ")}`);
  return [...tags][0];
}

async function download(url) {
  const response = await fetch(url, { redirect: "follow" });
  if (!response.ok) throw new Error(`HTTP ${response.status}`);
  return Buffer.from(await response.arrayBuffer());
}

// `swift package compute-checksum` is the SHA-256 of the archive bytes.
export async function verifyArchives(targets, fetchArchive = download) {
  const failures = [];
  for (const { name, url, checksum } of targets) {
    try {
      const bytes = await fetchArchive(url);
      if (bytes.subarray(0, 4).toString("binary") !== "PK\x03\x04") throw new Error("not a ZIP archive");
      const actual = createHash("sha256").update(bytes).digest("hex");
      if (actual !== checksum) throw new Error(`checksum ${actual} does not match ${checksum}`);
    } catch (error) {
      failures.push(`${name}: ${error.message}`);
    }
  }
  if (failures.length) throw new Error("Published archives do not match Package.swift:\n" + failures.join("\n"));
}

if (process.argv[1] && fileURLToPath(import.meta.url) === realpathSync(process.argv[1])) {
  const offline = process.argv.includes("--offline");
  const path = process.argv.slice(2).find(arg => !arg.startsWith("--")) ??
    fileURLToPath(new URL("../Packages/FlashpaperDeps/Package.swift", import.meta.url));
  try {
    const targets = parseBinaryTargets(await readFile(path, "utf8"));
    const tag = validateTargets(targets);
    if (!offline) await verifyArchives(targets);
    console.log(`${targets.length} binary targets reference ${tag}${offline ? "" : " and match their checksums"}`);
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
