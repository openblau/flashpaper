import assert from "node:assert/strict";
import { register } from "node:module";
import { describe, it } from "node:test";
import { digest } from "../dist/peer.js";

const mocks = {
  "firebase-functions/v2/https": "export const onRequest = (options, run) => Object.assign(run, { options });",
  "firebase-admin/app": "export const getApps = () => [{}]; export const initializeApp = () => {};",
  "firebase-admin/app-check": "export const getAppCheck = () => ({ verifyToken: async token => { if (token === 'bad') throw new Error(); return { appId: '1:31889313846:ios:fe0d6ded759890f4270897' }; } });",
  "firebase-admin/auth": "export const getAuth = () => ({ verifyIdToken: async () => { throw new Error('unexpected auth'); } });",
  "firebase-admin/firestore": "export const getFirestore = () => globalThis.__fpRoomDb;",
  "firebase-admin/messaging": "export const getMessaging = () => { throw new Error('a room never sends pushes'); };",
};
register(`data:text/javascript,${encodeURIComponent(`
const mocks = ${JSON.stringify(mocks)};
export async function resolve(specifier, context, next) {
  return Object.hasOwn(mocks, specifier) && /peer(Room|Push)\\.js$/.test(context.parentURL ?? "")
    ? { shortCircuit: true, url: "virtual:" + specifier } : next(specifier, context);
}
export async function load(url, context, next) {
  return url.startsWith("virtual:") ? { shortCircuit: true, format: "module", source: mocks[url.slice(8)] } : next(url, context);
}`)}`);
const { peerRoom, MAX_ROOM_REQUESTS_PER_MINUTE } = await import("../dist/peerRoom.js");

function database() {
  const records = {};
  const stored = value => ({ ...structuredClone({ ...value, expiresAt: 0 }), expiresAt: { toDate: () => value.expiresAt } });
  const ref = (name, id) => ({
    id, get: () => records[name]?.[id],
    set: value => { (records[name] ??= {})[id] = stored(value); }, delete: () => { delete records[name]?.[id]; },
  });
  return {
    records,
    collection: name => ({ doc: id => ref(name, id) }),
    runTransaction: async run => {
      let wrote = false;
      return run({
        get: async target => { assert.equal(wrote, false, "Firestore requires every read before the first write"); return { data: () => target.get() }; },
        set: (target, value) => { wrote = true; target.set(value); },
        delete: target => { wrote = true; target.delete(); },
      });
    },
  };
}

async function call(body, token = "phone") {
  const res = {
    statusCode: 200, set() {}, status(code) { this.statusCode = code; return this; },
    json(value) { this.body = value; return this; }, end() { return this; },
  };
  await peerRoom({
    method: "POST", body, rawBody: Buffer.from(JSON.stringify(body)), is: type => type === "application/json",
    get: name => name === "X-Firebase-AppCheck" ? token : undefined,
  }, res);
  return res;
}

const box = name => Buffer.from(name.padEnd(60, ".")).toString("base64url");
const room = { room: digest("room"), admin: digest("admin") };
const owner = { card: digest("owner"), owner: digest("owner key") };
const ada = { card: digest("ada"), owner: digest("ada key") };
const invite = { invite: digest("link") };

describe("group room HTTPS endpoint", () => {
  it("carries a group from the owner's link to a finished join, removal and close", async () => {
    const db = globalThis.__fpRoomDb = database();
    assert.equal((await call({ action: "open", ...room, ...owner, box: box("owner card") })).statusCode, 200);
    const route = digest("push route");
    db.collection("pushRoutes").doc(digest(route)).set({ token: "t", expiresAt: new Date(Date.now() + 1e6) });
    assert.equal((await call({ action: "invite", ...room, ...invite, box: box("key 0"), route })).statusCode, 204);

    const joined = await call({ action: "join", ...invite, ...ada, box: box("ada card") });
    assert.equal(joined.statusCode, 200);
    assert.equal(joined.body.grant, box("key 0"));
    assert.equal(Object.keys(joined.body.cards).length, 2);
    assert.deepEqual(db.records.pushRoutes, {}, "an older app must not be able to use the same link afterwards");

    const { version } = joined.body;
    assert.equal((await call({ action: "read", ...room, ...ada, admin: undefined, version })).statusCode, 400);
    const read = { action: "read", room: room.room, ...ada };
    assert.equal((await call({ ...read, version })).statusCode, 204);
    assert.equal((await call(read)).body.version, version);

    const removed = await call({ action: "rekey", ...room, version, drop: [ada.card], grants: { [owner.card]: box("key 1") } });
    assert.equal(removed.statusCode, 200);
    assert.equal((await call(read)).statusCode, 410);
    assert.equal((await call({ action: "close", ...room })).statusCode, 204);
    assert.equal((await call({ action: "read", room: room.room, ...owner })).statusCode, 404);
  });

  it("stores only hashed credentials", async () => {
    const db = globalThis.__fpRoomDb = database();
    await call({ action: "open", ...room, ...owner, box: box("owner card") });
    await call({ action: "invite", ...room, ...invite, box: box("key 0"), route: digest("push route") });
    await call({ action: "join", ...invite, ...ada, box: box("ada card") });
    const text = JSON.stringify(db.records);
    for (const secret of [room.room, room.admin, owner.owner, ada.owner, invite.invite, digest("push route")]) {
      assert.equal(text.includes(secret), false);
    }
  });

  it("refuses callers without a valid app credential, and limits each caller", async () => {
    const db = globalThis.__fpRoomDb = database();
    assert.equal((await call({ action: "open", ...room, ...owner, box: box("owner card") }, "bad")).statusCode, 401);
    assert.deepEqual(db.records, {});
    for (let i = 0; i < MAX_ROOM_REQUESTS_PER_MINUTE; i++) await call({ action: "read", room: room.room, ...ada }, "busy");
    const statuses = [];
    // Two calls at most cross a minute boundary, so one of them must be refused.
    for (let i = 0; i < MAX_ROOM_REQUESTS_PER_MINUTE + 1; i++) statuses.push((await call({ action: "read", room: room.room, ...ada }, "busy")).statusCode);
    assert.ok(statuses.includes(429));
  });
});
