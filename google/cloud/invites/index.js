import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { onRequest } from "firebase-functions/v2/https";
import { defineString, expr, projectID } from "firebase-functions/params";

const template = readFileSync(new URL("index.html", import.meta.url), "utf8");
// The page's script, icon, fonts and artwork ship inside this function, next to the template,
// and are served under /join/assets/<fingerprint>/. Hosting keeps only one release, so serving
// them from there could pair a page with another release's files. Here every fingerprint that
// resolves names exactly the bytes deployed with this template.
const art = new URL("art/", import.meta.url);
const manifest = JSON.parse(readFileSync(new URL("assets.json", art), "utf8"));
const types = { js: "text/javascript; charset=utf-8", png: "image/png", jpg: "image/jpeg",
  woff2: "font/woff2", txt: "text/plain; charset=utf-8" };
const pageAssets = new Map(manifest.files.map(name =>
  [name, { body: readFileSync(new URL(name.replace(/^art\//, ""), art)), type: types[name.split(".").pop()] }]));
const digest = createHash("sha256");
for (const [name, { body, type }] of pageAssets) {
  if (!type) throw new Error("Unexpected invitation asset " + name);
  digest.update(name + "\0").update(body).update("\0");
}
const assets = digest.digest("hex").slice(0, 16);
if (assets !== manifest.version || !pageAssets.has("open.js")) {
  throw new Error("Invitation assets do not match their fingerprint");
}
const ASSET_PATH = /^\/join\/assets\/([^/]+)\/(.+)$/;
const environment = defineString("FLASHPAPER_ENVIRONMENT", { default: "prod" });
const configuredBase = defineString("INVITE_BASE_URL", { default: "" });

function baseURL() {
  const base = new URL(configuredBase.value().trim() ||
    `https://${projectID.value() || "flashpaper-app"}.web.app/join/`);
  base.search = "";
  base.hash = "";
  if (!base.pathname.endsWith("/")) base.pathname += "/";
  return base.href;
}

function label(params, key) {
  const value = (params.get(key) ?? "").replace(/[\p{Cc}\u202a-\u202e\u2066-\u2069]/gu, "").trim();
  // Match the phone preview budget. Discard oversized or malformed labels.
  return Buffer.byteLength(value) <= 109 && !value.includes("\uFFFD") ? value : "";
}

function escapeHTML(value) {
  return value.replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;").replaceAll("'", "&#39;");
}

function previewQuery(group, admin) {
  // Build URLs from the two display labels only. Never reflect the incoming host or other parameters.
  const params = new URLSearchParams();
  if (group) params.set("group", group);
  if (admin) params.set("admin", admin);
  return params.size ? "?" + params.toString().replaceAll("+", "%20") : "";
}

function page(group, admin, base) {
  const query = previewQuery(group, admin);
  const title = "Join " + (group || "a group") + " on Flashpaper";
  const byline = admin ? "Invited by " + admin + ". " : "";
  const file = "card.jpg" + query;
  const fields = {
    group, admin, title, assets,
    description: byline + "Open the invitation on your phone to review the group before joining.",
    alt: (title + ". " + byline).trim(),
    url: query ? base + "invite" + query : base,
    image: base + file,
    preview: "/join/" + file,
  };
  return template.replace(/{{(\w+)}}/g, (_, field) => escapeHTML(fields[field]));
}

async function renderCard(group, admin) {
  const { render } = await import("./render.js");
  return render(group, admin);
}

export async function handleInvitePreview(req, res, render = renderCard) {
  if (req.method !== "GET" && req.method !== "HEAD") {
    res.set("Allow", "GET, HEAD").sendStatus(405);
    return;
  }
  if (req.originalUrl.length > 2048) {
    res.sendStatus(414);
    return;
  }
  const base = baseURL();
  const { pathname, searchParams } = new URL(req.originalUrl, base);
  const group = label(searchParams, "group");
  const admin = label(searchParams, "admin");
  res.set("X-Content-Type-Options", "nosniff");
  const assetPath = pathname.match(ASSET_PATH);
  if (assetPath) {
    const asset = assetPath[1] === assets ? pageAssets.get(assetPath[2]) : undefined;
    if (!asset) {
      // A page from another release. Fail without caching rather than pair it with these files.
      res.set("Cache-Control", "no-store").sendStatus(404);
      return;
    }
    res.set("Cache-Control", "public, max-age=31536000, immutable").set("Content-Type", asset.type);
    if (req.method === "HEAD") res.status(200).end();
    else res.send(asset.body);
  } else if (pathname === "/join/card.jpg") {
    const query = previewQuery(group, admin);
    // Hosting can reorder keys and encode spaces as +. Comparing raw query strings
    // would redirect a valid preview back to the URL the crawler just requested.
    const labels = new URLSearchParams(query);
    if (searchParams.size !== labels.size ||
        [...labels].some(([key, value]) => searchParams.get(key) !== value)) {
      res.redirect(301, "/join/card.jpg" + query);
      return;
    }
    res.set("Cache-Control", "public, max-age=3600, s-maxage=86400").type("jpg");
    if (req.method === "HEAD") {
      res.status(200).end();
      return;
    }
    const jpeg = await render(group || "A GROUP", admin);
    res.send(jpeg);
  } else if (["/join", "/join/", "/join/invite"].includes(pathname)) {
    // Never cache the HTML shell on shared CDN across releases so /join/assets/<fingerprint>/
    // always matches the live invitePreview instance serving the assets.
    res.set("Cache-Control", "no-cache, no-store, must-revalidate").type("html").send(page(group, admin, base));
  } else {
    res.sendStatus(404);
  }
}

export const invitePreview = onRequest({
  region: "us-central1", invoker: "public", maxInstances: 3, concurrency: 4,
  memory: "512MiB", timeoutSeconds: 15,
  serviceAccount: expr`flashpaper-${environment}-invites@${projectID}.iam.gserviceaccount.com`,
}, handleInvitePreview);
