import assert from "node:assert/strict";
import { test } from "node:test";
import { access, readFile } from "node:fs/promises";
import { FACES, WEB, assetVersion, extractArtwork, pageAssets } from "../../hosting/invite-assets.mjs";
import { STEPS, deploy } from "../../hosting/deploy-invites.mjs";
import { handleInvitePreview } from "../index.js";

const read = path => readFile(new URL(path, import.meta.url), "utf8");
const template = await read("../index.html");
const openScript = await read("../../hosting/public/join/open.js");
const unique = values => [...new Set(values)].sort();

async function serve(originalUrl, method = "GET") {
  const reply = { status: 200, headers: {} };
  const res = {
    set: (key, value) => { reply.headers[key.toLowerCase()] = value; return res; },
    type: value => res.set("Content-Type", value),
    status: code => { reply.status = code; return res; },
    sendStatus: code => { reply.status = code; return res; },
    send: value => { reply.body = value; return res; },
    end: () => res,
  };
  await handleInvitePreview({ method, originalUrl }, res);
  return reply;
}
const servedPage = async () => (await serve("/join/invite?group=Crew")).body;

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

test("the renderer serves every page asset from its own release under the template's fingerprint", async () => {
  const urls = [...template.matchAll(/(?:src|href|data-src)="(\/join\/[^"{]+[^"]*)"|url\((\/join\/[^)]+)\)/g)]
    .map(match => match[1] ?? match[2]);
  assert.equal(urls.length, 10);
  const names = await pageAssets();
  for (const url of urls) {
    const name = url.match(/^\/join\/assets\/\{\{assets}}\/(.+)$/)?.[1];
    assert.ok(names.includes(name), url);
  }

  const version = await assetVersion();
  const pageReply = await serve("/join/invite?group=Crew");
  const html = pageReply.body;
  assert.equal(pageReply.headers["cache-control"], "no-cache, no-store, must-revalidate");
  assert.equal(JSON.parse(await read("../art/assets.json")).version, version);
  assert.ok(html.includes(`<script type="module" src="/join/assets/${version}/open.js"></script>`));
  assert.equal(html.split(`/join/assets/${version}/`).length - 1, urls.length);
  assert.doesNotMatch(html, /\{\{assets}}|\?assets=/);
  // Relative, so the card comes from the same fingerprinted release as the script.
  assert.ok(openScript.includes("import('./art/card.js')"));

  // Every fingerprinted URL the page names is answered with exactly that release's bytes.
  for (const name of names) {
    const reply = await serve(`/join/assets/${version}/${name}`);
    assert.equal(reply.status, 200, name);
    assert.deepEqual(reply.body, await readFile(new URL(name, WEB)), name);
    assert.equal(reply.headers["cache-control"], "public, max-age=31536000, immutable", name);
    assert.ok(reply.headers["content-type"], name);
  }
  assert.equal((await serve(`/join/assets/${version}/open.js`, "HEAD")).body, undefined);

  // A page from another release fails visibly and leaves nothing cached under its fingerprint,
  // instead of loading this release's script and artwork.
  for (const url of [`/join/assets/${"0".repeat(16)}/open.js`, `/join/assets/${version}/assets.json`,
    `/join/assets/${version}/index.js`]) {
    const reply = await serve(url);
    assert.equal(reply.status, 404, url);
    assert.equal(reply.headers["cache-control"], "no-store", url);
  }

  // Hosting holds no files at that path and sends it to the renderer.
  const firebase = JSON.parse(await read("../../firebase.json"));
  assert.deepEqual(firebase.hosting.rewrites.find(rule => rule.source === "/join/assets/**")?.function,
    { functionId: "invitePreview", region: "us-central1" });
  await assert.rejects(access(new URL("assets", WEB)));
});

test("font faces agree across the extractor, template, web loader, renderer and card", async () => {
  const sorted = unique(FACES);
  assert.deepEqual(unique([...template.matchAll(/@font-face \{ font-family: (\w+); src: url\(\/join\/assets\/\{\{assets}}\/art\/(\w+)\.woff2\)/g)]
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
  assert.equal(pkg.scripts.deploy, "node ../hosting/deploy-invites.mjs");
  // Hosting adds the asset route first; the renderer then ships the template and its assets together.
  assert.deepEqual(STEPS, [["deploy", "--only", "hosting"], ["deploy", "--only", "functions:invites"]]);
  const calls = [];
  assert.equal(deploy(["--project", "flashpaper-staging"], (command, argv) => { calls.push([command, ...argv]); return 0; }), 0);
  assert.deepEqual(calls, STEPS.map(step => ["firebase", ...step, "--project", "flashpaper-staging"]));
  calls.length = 0;
  assert.equal(deploy([], (command, argv) => { calls.push(argv); return 2; }), 2);
  assert.equal(calls.length, 1, "a failed Hosting release must not ship the renderer");
  const prepare = await read("../../hosting/prepare-invite.mjs");
  assert.doesNotMatch(prepare, /--server|process\.argv/);
  assert.match(await read("../../../../docs/invite-preview/README.md"), /npm --prefix invites run deploy -- --project/);
});
