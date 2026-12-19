// Share the offline editor's artwork and layout without hosting its form or sample names.
import { copyFile, mkdir, readFile, writeFile } from "node:fs/promises";

const editor = await readFile(new URL("../../../docs/invite-preview/editor.html", import.meta.url), "utf8");

function extract(pattern) {
  const match = editor.match(pattern);
  if (!match) throw new Error("Missing invitation artwork in docs/invite-preview/editor.html: " + pattern);
  return match[1];
}

async function prepare(server) {
  const out = new URL(server ? "../invites/art/" : "public/join/art/", import.meta.url);
  await mkdir(out, { recursive: true });
  if (server) {
    await copyFile(new URL("public/join/flashpaper.png", import.meta.url), new URL("flashpaper.png", out));
  }

  for (const [id, file] of [["paper", "paper.jpg"], ["bg", "background.png"]]) {
    const data = extract(new RegExp(`<img id="${id}" hidden src="data:image/\\w+;base64,([^"]+)"`));
    await writeFile(new URL(file, out), Buffer.from(data, "base64"));
  }

  for (const face of ["Pen", "Body", "Bold", "Barlow", "Newsreader"]) {
    const data = extract(new RegExp(`font-family:${face};src:url\\(data:font/woff2;base64,([^)]+)\\)`));
    await writeFile(new URL(face + ".woff2", out), Buffer.from(data, "base64"));
  }

  const licenses = extract(/<!-- (Copyright[\s\S]*?)-->/);
  await writeFile(new URL("LICENSES.txt", out), licenses);
  const draw = extract(/<script>\s*(function draw\(canvas, group, inviter,[\s\S]*?\n})\s*const card=/);
  await writeFile(new URL("card.js", out), "export " + draw + "\n");
}

for (const server of process.argv.includes("--server") ? [true] : [false, true]) {
  await prepare(server);
}
