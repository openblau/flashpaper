// Shared by the Hosting predeploy hook, the renderer build and the contract tests.
import { createHash } from "node:crypto";
import { copyFile, mkdir, readFile, readdir, writeFile } from "node:fs/promises";

export const FACES = ["Pen", "Body", "Bold", "Barlow", "Newsreader"];
export const WEB = new URL("public/join/", import.meta.url);
export const SERVER = new URL("../invites/art/", import.meta.url);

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
  return files;
}

// Everything the invitation page loads under /join/assets/<version>/, in fingerprint order.
export async function pageAssets(web = WEB) {
  const art = (await readdir(new URL("art/", web))).sort().map(name => "art/" + name);
  return ["flashpaper.png", "open.js", ...art];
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
  for (const out of [new URL("art/", WEB), SERVER]) {
    await mkdir(out, { recursive: true });
    for (const [name, data] of Object.entries(files)) await writeFile(new URL(name, out), data);
  }
  for (const name of ["flashpaper.png", "open.js"]) await copyFile(new URL(name, WEB), new URL(name, SERVER));
  const manifest = { version: await assetVersion(), files: await pageAssets() };
  await writeFile(new URL("assets.json", SERVER), JSON.stringify(manifest) + "\n");
}
