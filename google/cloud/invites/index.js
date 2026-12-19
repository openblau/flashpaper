import { readFileSync } from "node:fs";
import { onRequest } from "firebase-functions/v2/https";

const template = readFileSync(new URL("index.html", import.meta.url), "utf8");
const base = "https://flashpaper-app.web.app/join/";

function label(params, key) {
  const value = (params.get(key) ?? "").replace(/[\p{Cc}\u202a-\u202e\u2066-\u2069]/gu, "").trim();
  // Match the phone preview budget. Discard oversized or malformed labels.
  return Buffer.byteLength(value) <= 109 && !value.includes("\uFFFD") ? value : "";
}

function escapeHTML(value) {
  return value.replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;").replaceAll("'", "&#39;");
}

function page(group, admin) {
  // Build URLs from the two display labels only. Never reflect the incoming host or other parameters.
  const params = new URLSearchParams();
  if (group) params.set("group", group);
  if (admin) params.set("admin", admin);
  const query = params.toString().replaceAll("+", "%20");
  const title = "Join " + (group || "a group") + " on Flashpaper";
  const byline = admin ? "Invited by " + admin + ". " : "";
  const version = "4";
  const file = (query ? "card.jpg?" + query + "&" : "invite-31.jpg?") + "v=" + version;
  const fields = {
    group, admin, title, version,
    description: byline + "Open the invitation on your phone to review the group before joining.",
    alt: (title + ". " + byline).trim(),
    url: query ? base + "invite?" + query : base,
    image: base + file,
    preview: "/join/" + file,
  };
  return template.replace(/{{(\w+)}}/g, (_, field) => escapeHTML(fields[field]));
}

export const invitePreview = onRequest({
  region: "us-central1", invoker: "public", maxInstances: 3, concurrency: 4,
  memory: "512MiB", timeoutSeconds: 15,
  serviceAccount: "flashpaper-prod-invites@flashpaper-app.iam.gserviceaccount.com",
}, async (req, res) => {
  if (req.method !== "GET" && req.method !== "HEAD") {
    res.set("Allow", "GET, HEAD").sendStatus(405);
    return;
  }
  if (req.originalUrl.length > 2048) {
    res.sendStatus(414);
    return;
  }
  const { pathname, searchParams } = new URL(req.originalUrl, base);
  const group = label(searchParams, "group");
  const admin = label(searchParams, "admin");
  res.set("X-Content-Type-Options", "nosniff");
  if (pathname === "/join/card.jpg") {
    const { render } = await import("./render.js");
    const jpeg = await render(group || "A GROUP", admin);
    res.set("Cache-Control", "public, max-age=3600, s-maxage=86400").type("jpg").send(jpeg);
  } else if (["/join", "/join/", "/join/invite"].includes(pathname)) {
    res.set("Cache-Control", "public, max-age=60, s-maxage=300").type("html").send(page(group, admin));
  } else {
    res.sendStatus(404);
  }
});
