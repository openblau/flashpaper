import assert from "node:assert/strict";
import { test } from "node:test";
import { digest, isInvalidTokenCode, MAX_PUSHES_PER_MINUTE, parseBody, parseRedeem, parseStream, peerMessage, redeemTicket, streamSession, transition } from "../dist/peer.js";

const route = digest("recipient");
const owner = digest("private");
const token = "token_".repeat(30);
const registration = { action: "register", route, owner, token };
const notify = { action: "notify", route, box: "a".repeat(96) };
const now = 180000;

test("requests accept only bounded routing fields and ciphertext", () => {
  assert.deepEqual(parseBody(registration), registration);
  assert.deepEqual(parseBody(notify), notify);
  for (const bad of [null, {}, { ...notify, token }, { ...notify, route: "x" },
    { ...notify, box: "a".repeat(257) }, { ...notify, title: "hello" },
    { ...registration, owner: route }, { ...registration, token: "short" }]) {
    assert.throws(() => parseBody(bad), { status: 400 });
  }
});

test("only the route owner can rotate and revoke a registration", () => {
  const first = transition(registration, undefined, now);
  assert.equal(first.ownerHash, digest(owner));
  assert.equal(first.owner, undefined);
  assert.throws(() => transition({ ...registration, owner: digest("other") }, first, now), { status: 403 });
  const second = transition({ ...registration, token: token + "b" }, first, now + 1);
  assert.equal(second.token, token + "b");
  const revoke = parseBody({ action: "revoke", route, owner });
  assert.throws(() => transition({ ...revoke, owner: digest("other") }, second, now), { status: 403 });
  assert.equal(transition(revoke, second, now), null);
});

test("expired or unknown routes fail closed and refresh cannot bypass limits", () => {
  let record = transition(registration, undefined, now);
  assert.throws(() => transition(notify, undefined, now), { status: 404 });
  assert.throws(() => transition(notify, record, record.expiresAt.getTime()), { status: 404 });
  for (let i = 0; i < MAX_PUSHES_PER_MINUTE; ++i) record = transition(notify, record, now);
  record = transition(registration, record, now);
  assert.throws(() => transition(notify, record, now), { status: 429 });
  assert.equal(transition(notify, record, now + 60000).count, 1);
  assert.equal(record.box, undefined);
});

test("FCM routes encrypted notify pushes with alert-priority APNs and silent pushes with background APNs", () => {
  const m = peerMessage(notify, token, now);
  assert.deepEqual(m.data, { type: "peer_sync_v1", route, box: notify.box });
  assert.equal(m.token, token);
  assert.equal(m.android.priority, "high");
  assert.equal(m.android.ttl, 86400_000);
  assert.equal(m.apns.headers["apns-push-type"], "alert");
  assert.equal(m.apns.headers["apns-priority"], "10");
  assert.deepEqual(m.apns.payload, {
    aps: {
      contentAvailable: true,
      sound: "default",
      alert: { title: "Flashpaper", body: "New Flash" },
      threadId: "flashpaper-peer",
    },
  });
  assert.equal(m.notification, undefined);
  assert.ok(Buffer.byteLength(JSON.stringify(m)) < 4096);

  const silent = { ...notify, action: "silent" };
  assert.deepEqual(parseBody(silent), silent);
  const s = peerMessage(silent, token, now);
  assert.deepEqual(s.data, m.data);
  assert.equal(s.android.priority, "high");
  assert.equal(s.apns.headers["apns-push-type"], "background");
  assert.equal(s.apns.headers["apns-priority"], "5");
  assert.deepEqual(s.apns.payload, { aps: { contentAvailable: true } });
  assert.ok(Buffer.byteLength(JSON.stringify(s)) < 4096);
});

test("group updates use the same private route, validation and quota with a fixed Apple alert", () => {
  const group = { ...notify, action: "group" };
  assert.deepEqual(parseBody(group), group);
  assert.throws(() => parseBody({ ...group, title: "Custom" }), { status: 400 });
  assert.throws(() => parseBody({ ...group, box: "a".repeat(257) }), { status: 400 });
  const record = transition(registration, undefined, now);
  assert.deepEqual(transition(group, record, now), transition(notify, record, now));
  assert.throws(() => transition(group, undefined, now), { status: 404 });
  const m = peerMessage(group, token, now);
  assert.equal(m.apns.headers["apns-push-type"], "alert");
  assert.equal(m.apns.headers["apns-priority"], "10");
  assert.equal(m.apns.payload.aps.contentAvailable, true);
  assert.equal(m.apns.payload.aps.alert.title, "Flashpaper");
  assert.equal(m.notification, undefined);
  assert.deepEqual(m.data, peerMessage(notify, token, now).data);
  assert.ok(Buffer.byteLength(JSON.stringify(m)) < 4096);
});

test("live pairing requires two active routes and proof of each side's own registration", () => {
  const peer = digest("other peer");
  const other = digest("other credential");
  const a = transition(registration, undefined, now);
  const b = transition({ ...registration, route: peer, owner: other }, undefined, now);
  const input = { action: "stream", route, peer, owner };
  const left = streamSession(input, a, b, now);
  const right = streamSession({ action: "stream", route: peer, peer: route, owner: other }, b, a, now);
  assert.equal(left.room, right.room);
  assert.notEqual(left.side, right.side);
  assert.throws(() => streamSession(input, b, a, now), { status: 403 });
  assert.throws(() => streamSession(input, undefined, b, now), { status: 403 });
  assert.throws(() => streamSession(input, a, b, b.expiresAt.getTime()), { status: 403 });
  // Only the caller's own route decides 403 (re-register); a dead peer route is 404 and must not.
  assert.throws(() => streamSession(input, a, undefined, now), { status: 404 });
  const stale = { ...b, expiresAt: new Date(now - 1) };
  assert.throws(() => streamSession(input, a, stale, now), { status: 404 });
  assert.throws(() => streamSession({ ...input, peer: route }, a, b, now), { status: 400 });
});

test("stream ticket redemption enforces format, expiry, and room validity", () => {
  const ticket = digest("ticket-secret");
  assert.equal(parseRedeem({ action: "redeem", ticket }), ticket);
  for (const bad of [null, {}, { action: "redeem", ticket: "short" }, { action: "redeem", ticket, extra: 1 }]) {
    assert.throws(() => parseRedeem(bad), { status: 400 });
  }
  const room = digest("room");
  assert.deepEqual(redeemTicket({ room, side: "a", expiresAt: new Date(now + 1000) }, now), { room, side: "a" });
  assert.throws(() => redeemTicket(undefined, now), { status: 403 });
  assert.throws(() => redeemTicket({ room, side: "a", expiresAt: new Date(now) }, now), { status: 403 });
  assert.throws(() => redeemTicket({ room: "bad", side: "a", expiresAt: new Date(now + 1000) }, now), { status: 403 });
});

test("stream requests validate every field before authentication and relay work", () => {
  const input = { action: "stream", route, owner, peer: digest("peer") };
  assert.deepEqual(parseStream(input), input);
  for (const bad of [null, {}, { ...input, owner: "invalid" }, { ...input, peer: route },
    { ...input, owner: route }, { ...input, extra: true }]) {
    assert.throws(() => parseStream(bad), { status: 400 });
    assert.throws(() => streamSession(bad, undefined, undefined, now), { status: 400 });
  }
});

test("all delivery paths recognize the same permanent token failures", () => {
  for (const code of ["UNREGISTERED", "INVALID_ARGUMENT", "messaging/registration-token-not-registered",
    "messaging/invalid-registration-token"]) {
    assert.equal(isInvalidTokenCode(code), true);
  }
  for (const code of [undefined, null, "messaging/internal-error", "messaging/third-party-auth-error"]) {
    assert.equal(isInvalidTokenCode(code), false);
  }
});

test("new stream tickets revalidate live routes while pre-upgrade tickets remain compatible", () => {
  const room = digest("room");
  const linked = {
    room,
    side: "a",
    expiresAt: new Date(now + 1000),
    routeId: digest(route),
    peerId: digest("peer-route"),
    ownerHash: digest(owner),
  };
  const incoming = transition(registration, undefined, now);
  const outgoing = transition({ ...registration, route: digest("peer-route"), owner: digest("other") }, undefined, now);
  assert.deepEqual(redeemTicket(linked, now, incoming, outgoing), { room, side: "a" });
  assert.throws(() => redeemTicket(linked, now, undefined, outgoing), { status: 403 });
  assert.throws(() => redeemTicket(linked, now, incoming, undefined), { status: 403 });
  assert.throws(() => redeemTicket(linked, now, { ...incoming, ownerHash: digest("wrong") }, outgoing), { status: 403 });
  assert.throws(() => redeemTicket(linked, now, { ...incoming, expiresAt: new Date(now) }, outgoing), { status: 403 });
  assert.throws(() => redeemTicket({ ...linked, peerId: undefined }, now, incoming, outgoing), { status: 403 });
});
