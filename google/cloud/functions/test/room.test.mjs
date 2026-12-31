import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { digest, Rejected } from "../dist/peer.js";
import {
  INVITE_LIFETIME_MS, joinRoom, leaveRoom, makeInvite, MAX_CARDS, openRoom, parseRoomRequest, readRoom, rekeyRoom,
  reply, ROOM_LIFETIME_MS, writeCard,
} from "../dist/room.js";

const now = 1_800_000_000_000;
const id = name => digest(name);
const box = name => Buffer.from(name.padEnd(60, ".")).toString("base64url");
const rejects = (status, run) => assert.throws(run, error => error instanceof Rejected && error.status === status);

const open = { action: "open", room: id("room"), admin: id("admin"), card: id("owner"), owner: id("owner key"), box: box("owner card") };
const link = { action: "invite", room: open.room, admin: open.admin, invite: id("link"), box: box("key 0"), route: id("push route") };
const standing = { action: "invite", room: open.room, admin: open.admin, invite: id("standing"), box: box("standing key 0") };
const joining = (name, invite = link.invite) =>
  ({ action: "join", invite, card: id(name), owner: id(name + " key"), box: box(name + " card") });

const fresh = () => openRoom(open, undefined, now);

describe("group rooms", () => {
  it("lets a phone with a link join and see everyone while the owner does nothing", () => {
    const room = fresh();
    const invite = makeInvite(link, room, undefined, now);
    const joined = joinRoom(joining("ada"), invite, room, now + 1000);
    assert.equal(joined.grant, link.box);
    assert.deepEqual(Object.keys(reply(joined.room, id("ada")).cards).sort(), [id("owner"), id("ada")].sort());
    // The owner's phone finds the new member the next time it looks.
    const read = readRoom({ action: "read", room: open.room, card: open.card, owner: open.owner, version: room.version }, joined.room, now + 2000);
    assert.equal(read.unchanged, false);
    assert.equal(reply(read.room, open.card).cards[id("ada")].box, box("ada card"));
  });

  it("admits one phone per link, and only that phone may repeat a request whose reply was lost", () => {
    const room = fresh();
    const first = joinRoom(joining("ada"), makeInvite(link, room, undefined, now), room, now);
    const again = joinRoom(joining("ada"), first.invite, first.room, now + 5000);
    assert.equal(again.room, first.room);
    assert.equal(again.grant, link.box);
    rejects(410, () => joinRoom(joining("bob"), first.invite, first.room, now + 5000));
    // Same card name, different credential.
    rejects(410, () => joinRoom({ ...joining("ada"), owner: id("thief") }, first.invite, first.room, now + 5000));
  });

  it("keeps a used link used, and never extends it, when the owner renews its key", () => {
    const room = fresh();
    const invite = makeInvite(link, room, undefined, now);
    const used = joinRoom(joining("ada"), invite, room, now);
    const renewed = makeInvite({ ...link, box: box("key 1") }, used.room, used.invite, now + 3600_000);
    assert.equal(renewed.expiresAt.getTime(), now + INVITE_LIFETIME_MS);
    rejects(410, () => joinRoom(joining("bob"), renewed, used.room, now + 3600_000));
    rejects(410, () => joinRoom(joining("bob"), invite, room, now + INVITE_LIFETIME_MS));
    rejects(404, () => joinRoom(joining("bob"), undefined, undefined, now));
  });

  it("never lets a removed phone back in with the link it used before", () => {
    const room = fresh();
    const used = joinRoom(joining("ada"), makeInvite(link, room, undefined, now), room, now);
    const removed = rekeyRoom({ action: "rekey", room: open.room, admin: open.admin, version: used.room.version,
      drop: [id("ada")], grants: { [open.card]: box("owner grant") } }, used.room, now + 1);
    const renewed = makeInvite({ ...link, box: box("key 1") }, removed, used.invite, now + 2);
    rejects(410, () => joinRoom(joining("ada"), renewed, removed, now + 3));
    rejects(410, () => readRoom({ action: "read", room: open.room, card: id("ada"), owner: id("ada key") }, removed, now + 3));
    rejects(410, () => writeCard({ action: "write", room: open.room, card: id("ada"), owner: id("ada key"), box: box("x") }, removed, now + 3));
    // A new link admits the same phone again.
    const next = makeInvite({ ...link, invite: id("link 2"), box: box("key 1") }, removed, undefined, now + 4);
    assert.ok(joinRoom(joining("ada", id("link 2")), next, removed, now + 5).room.cards[id("ada")]);
  });

  it("holds an invitation back until it carries the key that replaced its own", () => {
    const room = fresh();
    const invite = makeInvite(standing, room, undefined, now);
    const rekeyed = rekeyRoom({ action: "rekey", room: open.room, admin: open.admin, version: room.version, drop: [],
      grants: { [open.card]: box("owner grant") } }, room, now);
    rejects(409, () => joinRoom(joining("ada", standing.invite), invite, rekeyed, now));
    const renewed = makeInvite({ ...standing, box: box("standing key 1") }, rekeyed, invite, now);
    assert.equal(joinRoom(joining("ada", standing.invite), renewed, rekeyed, now).grant, box("standing key 1"));
  });

  it("lets several phones use a standing invitation", () => {
    let room = fresh();
    const invite = makeInvite(standing, room, undefined, now);
    for (const name of ["ada", "bob", "cyd"]) room = joinRoom(joining(name, standing.invite), invite, room, now).room;
    assert.equal(Object.keys(room.cards).length, 4);
  });

  it("changes the key for every remaining phone at once or not at all", () => {
    const first = joinRoom(joining("ada"), makeInvite(link, fresh(), undefined, now), fresh(), now).room;
    const rekey = { action: "rekey", room: open.room, admin: open.admin, version: first.version, drop: [],
      grants: { [open.card]: box("owner grant"), [id("ada")]: box("ada grant") } };
    rejects(409, () => rekeyRoom({ ...rekey, version: first.version - 1 }, first, now));
    rejects(409, () => rekeyRoom({ ...rekey, grants: { [open.card]: box("owner grant") } }, first, now));
    rejects(403, () => rekeyRoom({ ...rekey, admin: id("ada key") }, first, now));
    const changed = rekeyRoom(rekey, first, now);
    assert.equal(changed.epoch, 1);
    // Each phone receives its own key and never sees that another phone has one.
    assert.equal(reply(changed, id("ada")).grant, box("ada grant"));
    assert.equal(JSON.stringify(reply(changed, id("ada"))).includes(box("owner grant")), false);
    const written = writeCard({ action: "write", room: open.room, card: id("ada"), owner: id("ada key"), box: box("ada card 1") }, changed, now);
    assert.equal(written.cards[id("ada")].grant, box("ada grant"));
  });

  it("only lets a phone change or remove its own card", () => {
    const room = joinRoom(joining("ada"), makeInvite(link, fresh(), undefined, now), fresh(), now).room;
    const mine = { room: open.room, card: id("ada"), owner: id("ada key") };
    rejects(403, () => writeCard({ ...mine, action: "write", owner: id("bob key"), box: box("x") }, room, now));
    rejects(403, () => leaveRoom({ ...mine, action: "leave", owner: id("bob key") }, room, now));
    rejects(403, () => openRoom({ ...open, admin: id("ada key") }, room, now));
    rejects(403, () => makeInvite({ ...link, admin: id("ada key") }, room, undefined, now));
    rejects(404, () => readRoom({ ...mine, action: "read" }, undefined, now));
    assert.equal(leaveRoom({ ...mine, action: "leave" }, room, now).cards[id("ada")], undefined);
  });

  it("answers an unchanged room briefly, keeps a used room alive and lets an unused one expire", () => {
    const room = fresh();
    const read = { action: "read", room: open.room, card: open.card, owner: open.owner, version: room.version };
    const same = readRoom(read, room, now + 1000);
    assert.deepEqual([same.unchanged, same.renewed], [true, false]);
    const later = readRoom(read, room, now + 2 * 86400_000);
    assert.equal(later.renewed, true);
    assert.equal(later.room.expiresAt.getTime(), now + 2 * 86400_000 + ROOM_LIFETIME_MS);
    rejects(404, () => readRoom(read, room, now + ROOM_LIFETIME_MS));
    // Opening the same room again after a reinstall changes nothing.
    assert.equal(openRoom(open, room, now + 1000), room);
    assert.equal(openRoom({ ...open, box: box("renamed") }, room, now + 1000).version, room.version + 1);
  });

  it("limits a room to a fixed number of phones", () => {
    let room = fresh();
    const invite = makeInvite(standing, room, undefined, now);
    for (let i = 1; i < MAX_CARDS; i++) room = joinRoom(joining("p" + i, standing.invite), invite, room, now).room;
    rejects(409, () => joinRoom(joining("one more", standing.invite), invite, room, now));
  });

  it("rejects malformed requests", () => {
    for (const good of [open, link, standing, joining("ada")]) assert.deepEqual(parseRoomRequest(good), good);
    for (const bad of [null, [], {}, { ...open, extra: 1 }, { ...open, box: "short" }, { ...open, room: "x" }, { ...link, route: 1 },
      { action: "read", room: id("r"), card: id("c"), owner: id("o"), version: -1 },
      { action: "rekey", room: id("r"), admin: id("a"), version: 1, drop: ["x"], grants: {} },
      { action: "rekey", room: id("r"), admin: id("a"), version: 1, drop: [], grants: { __proto__: null, x: box("x") } },
      { action: "delete", room: id("r") }]) rejects(400, () => parseRoomRequest(bad));
  });
});
