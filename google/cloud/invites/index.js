import { readFileSync } from "node:fs";
import { onRequest } from "firebase-functions/v2/https";
import { defineString, expr, projectID } from "firebase-functions/params";

const template = readFileSync(new URL("index.html", import.meta.url), "utf8");
// Written by hosting/prepare-invite.mjs from the Hosting bundle built alongside this renderer.
const { version: assets } = JSON.parse(readFileSync(new URL("art/assets.json", import.meta.url), "utf8"));
if (!/^[0-9a-f]{16}$/.test(assets)) throw new Error("Invalid invitation asset fingerprint");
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
  const { pathname, search, searchParams } = new URL(req.originalUrl, base);
  const group = label(searchParams, "group");
  const admin = label(searchParams, "admin");
  res.set("X-Content-Type-Options", "nosniff");
  if (pathname === "/join/card.jpg") {
    const query = previewQuery(group, admin);
    if (search !== query) {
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
    res.set("Cache-Control", "public, max-age=60, s-maxage=300").type("html").send(page(group, admin, base));
  } else {
    res.sendStatus(404);
  }
}

export const invitePreview = onRequest({
  region: "us-central1", invoker: "public", maxInstances: 3, concurrency: 4,
  memory: "512MiB", timeoutSeconds: 15,
  serviceAccount: expr`flashpaper-${environment}-invites@${projectID}.iam.gserviceaccount.com`,
}, handleInvitePreview);
