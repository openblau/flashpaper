import assert from "node:assert/strict";
import { test } from "node:test";
import { access, readFile } from "node:fs/promises";
import { FACES, WEB, assetVersion, extractArtwork } from "../../hosting/invite-assets.mjs";
import { handleInvitePreview } from "../index.js";

const read = path => readFile(new URL(path, import.meta.url), "utf8");
const template = await read("../index.html");
const openScript = await read("../../hosting/public/join/open.js");
const unique = values => [...new Set(values)].sort();

async function servedPage() {
  let body;
  const res = { set: () => res, type: () => res, send: value => { body = value; return res; } };
  await handleInvitePreview({ method: "GET", originalUrl: "/join/invite?group=Crew" }, res);
  return body;
}

test("both generated card bundles export draw with an injectable art parameter", async () => {
  for (const path of ["../../hosting/public/join/art/card.js", "../art/card.js"]) {
    const source = await read(path);
    assert.match(source, /^export function draw\(canvas, group, inviter, art = \{/, path);
    // The web default reads the page's hidden artwork elements; the server passes its own.
    for (const id of ["bg", "paper", "icon"]) assert.ok(source.includes(`querySelector('#${id}')`), id);
    assert.equal(typeof (await import(new URL(path, import.meta.url))).draw, "function");
  }
});

test("every element open.js and the web card read exists in the invitation template", async () => {
  const ids = new Set([...template.matchAll(/\sid="([\w-]+)"/g)].map(match => match[1]));
  const card = await read("../../hosting/public/join/art/card.js");
  const wanted = unique([
    ...[...openScript.matchAll(/getElementById\('([\w-]+)'\)/g)].map(match => match[1]),
    ...[...card.matchAll(/querySelector\('#([\w-]+)'\)/g)].map(match => match[1]),
  ]);
  assert.deepEqual(wanted, ["actions", "bg", "card", "generic", "icon", "message", "open", "paper"]);
  for (const id of wanted) assert.ok(ids.has(id), "missing #" + id);
  assert.ok(openScript.includes("img[data-src]"));
  assert.deepEqual([...template.matchAll(/<img id="(\w+)" hidden data-src=/g)].map(match => match[1]), ["bg", "paper", "icon"]);
});

test("every /join/ asset in the template is a Hosting file stamped with the asset fingerprint", async () => {
  const urls = [...template.matchAll(/(?:src|href|data-src)="(\/join\/[^"{]+[^"]*)"|url\((\/join\/[^)]+)\)/g)]
    .map(match => match[1] ?? match[2]);
  assert.equal(urls.length, 10);
  for (const url of urls) {
    const [path, query] = url.split("?");
    assert.equal(query, "assets={{assets}}", url);
    await access(new URL(path.slice("/join/".length), WEB));
  }

  const version = await assetVersion();
  const html = await servedPage();
  assert.equal(JSON.parse(await read("../art/assets.json")).version, version);
  assert.ok(html.includes(`<script type="module" src="/join/open.js?assets=${version}"></script>`));
  assert.equal(html.split("?assets=" + version).length - 1, urls.length);
  assert.doesNotMatch(html, /\{\{assets}}/);
  assert.ok(openScript.includes("import('./art/card.js' + new URL(import.meta.url).search)"));
});

test("font faces agree across the extractor, template, web loader, renderer and card", async () => {
  const sorted = unique(FACES);
  assert.deepEqual(unique([...template.matchAll(/@font-face \{ font-family: (\w+); src: url\(\/join\/art\/(\w+)\.woff2/g)]
    .map(([, family, file]) => { assert.equal(family, file); return family; })), sorted);
  const webFaces = openScript.match(/\[('[^\]]+')\]\.map\(face => document\.fonts\.load/);
  assert.deepEqual(unique(JSON.parse("[" + webFaces[1].replaceAll("'", '"') + "]")), sorted);
  const renderer = await read("../render.js").then(source => source.match(/for \(const face of (\[[^\]]+\])\)/)[1]);
  assert.deepEqual(unique(JSON.parse(renderer)), sorted);
  const card = await read("../../hosting/public/join/art/card.js");
  const used = unique([...card.matchAll(/set\(\w+, '(\w+)'/g)].map(match => match[1]));
  assert.ok(used.length > 0);
  for (const face of used) assert.ok(FACES.includes(face), face);
});

test("extraction fails clearly when the editor is missing any shared piece", async () => {
  const font = face => `font-family:${face};src:url(data:font/woff2;base64,${Buffer.from(face).toString("base64")})`;
  const editor = [
    `<img id="paper" hidden src="data:image/jpeg;base64,${Buffer.from("paper").toString("base64")}">`,
    `<img id="bg" hidden src="data:image/png;base64,${Buffer.from("bg").toString("base64")}">`,
    `<style>${FACES.map(font).join("}")}</style>`,
    "<!-- Copyright synthetic -->",
    "<script>\nfunction draw(canvas, group, inviter, art = {}) {\n  return art\n}\nconst card=1</script>",
  ].join("\n");
  const files = extractArtwork(editor);
  assert.deepEqual(Object.keys(files).sort(), ["LICENSES.txt", "background.png", "card.js", "paper.jpg",
    ...FACES.map(face => face + ".woff2")].sort());
  assert.equal(files["paper.jpg"].toString(), "paper");
  assert.match(files["card.js"], /^export function draw\(canvas, group, inviter, art = \{\}\)/);
  for (const piece of ['id="bg"', "font-family:Newsreader", "Copyright", "function draw("]) {
    assert.throws(() => extractArtwork(editor.replace(piece, "removed")), /Missing invitation artwork in docs\/invite-preview\/editor\.html/, piece);
  }
});

test("each deploy path builds both bundles and the documented release ships both targets", async () => {
  const firebase = JSON.parse(await read("../../firebase.json"));
  assert.deepEqual(firebase.hosting.predeploy, ["node hosting/prepare-invite.mjs"]);
  const invites = firebase.functions.find(codebase => codebase.codebase === "invites");
  assert.deepEqual(invites.predeploy, ['npm --prefix "$RESOURCE_DIR" run build']);
  const pkg = JSON.parse(await read("../package.json"));
  assert.equal(pkg.scripts.build, "node ../hosting/prepare-invite.mjs");
  assert.equal(pkg.scripts.deploy, "firebase deploy --only functions:invites,hosting");
  const prepare = await read("../../hosting/prepare-invite.mjs");
  assert.doesNotMatch(prepare, /--server|process\.argv/);
  assert.match(await read("../../../../docs/invite-preview/README.md"), /npm --prefix invites run deploy -- --project/);
});
