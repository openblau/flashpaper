// Shared by the Hosting predeploy hook, the renderer build and the contract tests.
import { createHash } from "node:crypto";
import { copyFile, mkdir, readFile, rm, writeFile } from "node:fs/promises";

export const FACES = ["Pen", "Body", "Bold", "Barlow", "Newsreader"];
export const ASSET_TYPES = {
  js: "text/javascript; charset=utf-8",
  png: "image/png",
  jpg: "image/jpeg",
  woff2: "font/woff2",
  txt: "text/plain; charset=utf-8",
};
export const WEB = new URL("public/join/", import.meta.url);
export const SERVER = new URL("../invites/art/", import.meta.url);

export function expectedArtworkNames() {
  return ["background.png", "card.js", "LICENSES.txt", "paper.jpg", ...FACES.map(face => face + ".woff2")].sort();
}

function assertSupportedAssetName(name) {
  const ext = name.split(".").pop();
  if (!ext || !ASSET_TYPES[ext]) {
    throw new Error("Unexpected invitation asset " + name);
  }
}

function extract(editor, pattern) {
  const match = editor.match(pattern);
  if (!match) throw new Error("Missing invitation artwork in docs/invite-preview/editor.html: " + pattern);
  return match[1];
}

// Every file both bundles share, keyed by name. Throws if the editor lacks any piece.
export function extractArtwork(editor) {
  const files = {};
  for (const [id, file] of [["paper", "paper.jpg"], ["bg", "background.png"]]) {
    const data = extract(editor, new RegExp(`<img id="${id}" hidden src="data:image/\\w+;base64,([^"]+)"`));
    files[file] = Buffer.from(data, "base64");
  }
  for (const face of FACES) {
    const data = extract(editor, new RegExp(`font-family:${face};src:url\\(data:font/woff2;base64,([^)]+)\\)`));
    files[face + ".woff2"] = Buffer.from(data, "base64");
  }
  files["LICENSES.txt"] = extract(editor, /<!-- (Copyright[\s\S]*?)-->/);
  const draw = extract(editor, /<script>\s*(function draw\(canvas, group, inviter,[\s\S]*?\n})\s*const card=/);
  files["card.js"] = "export " + draw + "\n";
  for (const name of Object.keys(files)) assertSupportedAssetName(name);
  return files;
}

// Everything the invitation page loads under /join/assets/<version>/, in deterministic fingerprint order.
// Never scans directories with readdir(), so stray dotfiles (.DS_Store) or stale files can never enter assets.json.
export async function pageAssets(web = WEB) {
  const art = expectedArtworkNames().map(name => "art/" + name);
  const all = ["flashpaper.png", "open.js", ...art];
  for (const name of all) assertSupportedAssetName(name);
  void web;
  return all;
}

// Fingerprint of the page assets. The renderer serves them itself under a path that
// contains this fingerprint, so the template and its assets always ship in one release.
export async function assetVersion(web = WEB) {
  const hash = createHash("sha256");
  for (const name of await pageAssets(web)) {
    hash.update(name + "\0").update(await readFile(new URL(name, web))).update("\0");
  }
  return hash.digest("hex").slice(0, 16);
}

// Always build the Hosting and renderer bundles together from one read of the editor.
export async function prepare() {
  const editor = await readFile(new URL("../../../docs/invite-preview/editor.html", import.meta.url), "utf8");
  const files = extractArtwork(editor);
  const expected = expectedArtworkNames();
  const actual = Object.keys(files).sort();
  if (actual.length !== expected.length || actual.some((name, idx) => name !== expected[idx])) {
    throw new Error("Extracted invitation artwork does not match expected manifest");
  }
  for (const out of [new URL("art/", WEB), SERVER]) {
    await rm(out, { recursive: true, force: true });
    await mkdir(out, { recursive: true });
    for (const [name, data] of Object.entries(files)) await writeFile(new URL(name, out), data);
  }
  for (const name of ["flashpaper.png", "open.js"]) await copyFile(new URL(name, WEB), new URL(name, SERVER));
  const manifest = { version: await assetVersion(), files: await pageAssets() };
  await writeFile(new URL("assets.json", SERVER), JSON.stringify(manifest) + "\n");
}
