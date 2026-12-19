import assert from "node:assert/strict";
import { after, before, test } from "node:test";
import { once } from "node:events";
import express from "express";
import { loadImage } from "@napi-rs/canvas";
import { invitePreview } from "../index.js";

let server, base;
before(async () => {
  server = express().use(invitePreview).listen(0, "127.0.0.1");
  await once(server, "listening");
  base = "http://127.0.0.1:" + server.address().port;
});
after(() => server.close());

test("previews expose only display labels, with no script or fragment required", async () => {
  const query = "?group=Weekend%20%2B%20Crew&admin=Jo%20%26%20Zo%C3%AB";
  const page = await fetch(base + "/join/invite" + query + "&token=secret#private");
  const html = await page.text();
  assert.equal(page.status, 200);
  assert.match(html, /property="og:title" content="Join Weekend \+ Crew on Flashpaper"/);
  assert.match(html, /property="og:description" content="Invited by Jo &amp; Zoë\./);
  assert.doesNotMatch(html, /private|secret|\{\{\w+}}/);
  const url = "https://flashpaper-app.web.app/join/";
  const escaped = query.replace("&", "&amp;");
  const image = "card.jpg" + escaped;
  assert.ok(html.includes('src="/join/open.js"'));
  assert.ok(html.includes('src="/join/' + image + '"'));
  assert.ok(html.includes('property="og:url" content="' + url + "invite" + escaped + '"'));
  for (const tag of ["og:image", "twitter:image"]) {
    assert.ok(html.includes(tag + '" content="' + url + image + '"'));
  }
  assert.equal(html, await (await fetch(base + "/join/" + query)).text());
});

test("legacy, group-only, and admin-only invitations have sensible defaults", async () => {
  const generic = await (await fetch(base + "/join/")).text();
  assert.ok(generic.includes('property="og:image" content="https://flashpaper-app.web.app/join/card.jpg"'));
  assert.doesNotMatch(generic, /Invited by/);
  assert.equal(generic, await (await fetch(base + "/join/?group=%20&admin=" + "a".repeat(110))).text());
  const group = await (await fetch(base + "/join/?group=Team")).text();
  assert.match(group, /card.jpg\?group=Team"/);
  assert.doesNotMatch(group, /Invited by/);
  const by = await (await fetch(base + "/join/?admin=Ava")).text();
  assert.match(by, /Invited by Ava/);
  assert.match(by, /Join a group on Flashpaper/);
});

test("retired card URLs keep the labels and redirect to the single production image", async () => {
  const query = "?group=Weekend%20%2B%20Crew&admin=Jo%20%26%20Zo%C3%AB";
  for (let version = 1; version <= 7; version++) {
    const old = query + "&v=" + version + "&token=secret";
    const res = await fetch(base + "/join/card.jpg" + old, {redirect: "manual"});
    assert.equal(res.status, 301);
    assert.equal(res.headers.get("location"), "/join/card.jpg" + query);
    const html = await (await fetch(base + "/join/invite" + old)).text();
    assert.doesNotMatch(html, /[?&]v=|&amp;v=|secret/);
  }
  const generic = await fetch(base + "/join/card.jpg?v=7", {redirect: "manual"});
  assert.equal(generic.headers.get("location"), "/join/card.jpg");
  assert.equal((await fetch(base + "/join/card.jpg")).headers.get("content-type"), "image/jpeg");
});

test("labels cannot insert HTML, redirect image requests or inject bidi overrides", async () => {
  const group = encodeURIComponent('"><script>alert(1)</script>');
  const html = await (await fetch(base + "/join/?group=" + group + "&admin=A%0A%E2%80%AEB")).text();
  assert.match(html, /&quot;&gt;&lt;script&gt;/);
  assert.match(html, /Invited by AB/);
  assert.doesNotMatch(html, /<script>alert/);
  assert.equal((await fetch(base + "/join/?group=" + "a".repeat(2048))).status, 414);
  assert.equal((await fetch(base + "/join/", {method: "POST"})).status, 405);
  assert.equal((await fetch(base + "/other")).status, 404);
});

test("each name independently changes the cached 1200 × 630 JPEG", async () => {
  const cards = await Promise.all(["group=Music&admin=Jo", "group=Music&admin=Ben", "group=Art&admin=Jo"]
    .map(async query => {
      const response = await fetch(base + "/join/card.jpg?" + query);
      assert.equal(response.headers.get("content-type"), "image/jpeg");
      assert.match(response.headers.get("cache-control"), /public/);
      const bytes = Buffer.from(await response.arrayBuffer());
      const image = await loadImage(bytes);
      assert.deepEqual([image.width, image.height], [1200, 630]);
      return bytes;
    }));
  assert.notDeepEqual(cards[0], cards[1]);
  assert.notDeepEqual(cards[0], cards[2]);
});

test("different emoji in otherwise identical titles render distinct glyphs", async () => {
  const image = async emoji => Buffer.from(await (await fetch(base + "/join/card.jpg?group=Weekend%20" + emoji)).arrayBuffer());
  assert.notDeepEqual(await image("🚀"), await image("🎉"));
});
