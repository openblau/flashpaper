import assert from "node:assert/strict";
import { register } from "node:module";
import { describe, it } from "node:test";
import { digest } from "../dist/peer.js";

const virtualPeerPushLoader = `
export async function resolve(specifier, context, nextResolve) {
  if (context.parentURL !== ${JSON.stringify(new URL("../dist/peerPush.js", import.meta.url).href)}) {
    return nextResolve(specifier, context);
  }
  if (["firebase-functions/v2/https", "firebase-admin/app", "firebase-admin/app-check",
    "firebase-admin/auth", "firebase-admin/firestore", "firebase-admin/messaging"].includes(specifier)) {
    return { shortCircuit: true, url: "virtual:" + specifier };
  }
  return nextResolve(specifier, context);
}
export async function load(url, context, nextLoad) {
  if (url === "virtual:firebase-functions/v2/https") {
    return { shortCircuit: true, format: "module",
      source: "export const onRequest = (options, run) => Object.assign(run, { options });" };
  }
  if (url === "virtual:firebase-admin/app") {
    return { shortCircuit: true, format: "module",
      source: "export const getApps = () => [{}]; export const initializeApp = () => {};" };
  }
  if (url === "virtual:firebase-admin/app-check") {
    return { shortCircuit: true, format: "module",
      source: "export const getAppCheck = () => ({ verifyToken: async token => { globalThis.__fpPeerPushMock.authCalls++; return { appId: '1:31889313846:ios:fe0d6ded759890f4270897' }; } });" };
  }
  if (url === "virtual:firebase-admin/auth") {
    return { shortCircuit: true, format: "module", source: "export const getAuth = () => ({ verifyIdToken: async () => { throw new Error('unexpected auth'); } });" };
  }
  if (url === "virtual:firebase-admin/firestore") {
    return { shortCircuit: true, format: "module", source: "export const getFirestore = () => globalThis.__fpPeerPushMock.db;" };
  }
  if (url === "virtual:firebase-admin/messaging") {
    return { shortCircuit: true, format: "module", source: "export const getMessaging = () => globalThis.__fpPeerPushMock.messaging;" };
  }
  return nextLoad(url, context);
}
`;

register(`data:text/javascript,${encodeURIComponent(virtualPeerPushLoader)}`);
const { peerPush } = await import("../dist/peerPush.js");

function request(body, appCheck = "synthetic-app-check") {
  return {
    method: "POST",
    body,
    rawBody: Buffer.from(JSON.stringify(body)),
    is: type => type === "application/json",
    get: name => name === "X-Firebase-AppCheck" ? appCheck : undefined,
  };
}

function response() {
  return {
    statusCode: 200,
    set() {},
    status(code) { this.statusCode = code; return this; },
    json(value) { this.body = value; return this; },
    end() { return this; },
  };
}

function fixture(send) {
  const records = { pushLimits: {}, pushRouteLimits: {}, pushRoutes: {}, streamTickets: {} };
  const deleted = [];
  const refs = new Map();
  const db = {
    collection(name) {
      return {
        doc(id) {
          const key = `${name}/${id}`;
          if (!refs.has(key)) {
            refs.set(key, {
              id,
              data: () => records[name][id],
              set: async value => {
                const stored = { ...value };
                if (value.expiresAt instanceof Date) stored.expiresAt = { toDate: () => value.expiresAt };
                records[name][id] = stored;
              },
              delete: async () => { delete records[name][id]; deleted.push(key); },
            });
          }
          return refs.get(key);
        },
      };
    },
    async getAll(...docs) {
      return docs.map(ref => ({ data: () => ref.data() }));
    },
    async runTransaction(run) {
      return run({
        get: async ref => ({ data: () => ref.data() }),
        set: (ref, value) => ref.set(value),
        delete: ref => ref.delete(),
      });
    },
  };
  return {
    db,
    records,
    deleted,
    authCalls: 0,
    messaging: { send },
  };
}

describe("paired push HTTPS endpoint", () => {
  it("validates the complete body before authentication or quota work", async () => {
    const mock = fixture(async () => assert.fail("malformed requests must not reach FCM"));
    globalThis.__fpPeerPushMock = mock;
    const malformed = [
      { action: "stream", route: digest("route"), peer: digest("peer"), owner: "invalid" },
      { action: "notify", route: digest("route"), box: "a".repeat(96), extra: true },
      { action: "register", route: digest("route"), owner: digest("owner"), token: "short" },
    ];
    for (const body of malformed) {
      const res = response();
      await peerPush(request(body), res);
      assert.equal(res.statusCode, 400);
    }
    assert.equal(mock.authCalls, 0);
    assert.deepEqual(mock.records.pushLimits, {});
  });

  it("retires every permanent token failure without deleting a newer registration", async () => {
    const route = digest("recipient");
    const routeId = digest(route);
    for (const rotateDuringCleanup of [false, true]) {
      const mock = fixture(async () => {
        const error = new Error("synthetic stale token");
        error.code = "messaging/invalid-registration-token";
        if (rotateDuringCleanup) mock.records.pushRoutes[routeId].token = "new-token";
        throw error;
      });
      mock.records.pushRoutes[routeId] = {
        ownerHash: digest("owner"),
        token: "old-token",
        expiresAt: { toDate: () => new Date(Date.now() + 60_000) },
        window: 0,
        count: 0,
      };
      globalThis.__fpPeerPushMock = mock;
      const res = response();
      await peerPush(request({ action: "notify", route, box: "a".repeat(96) }), res);
      assert.equal(res.statusCode, 404);
      assert.equal(mock.authCalls, 1);
      if (rotateDuringCleanup) {
        assert.equal(mock.records.pushRoutes[routeId].token, "new-token");
        assert.deepEqual(mock.deleted, []);
      } else {
        assert.equal(mock.records.pushRoutes[routeId], undefined);
        assert.deepEqual(mock.deleted, [`pushRoutes/${routeId}`]);
      }
    }
  });

  it("rejects removed stream and redeem actions with 400 before auth or quota work", async () => {
    const mock = fixture(async () => assert.fail("removed relay actions must not reach FCM"));
    globalThis.__fpPeerPushMock = mock;
    for (const body of [
      { action: "stream", route: digest("route"), owner: digest("owner"), peer: digest("peer") },
      { action: "redeem", ticket: digest("ticket-secret") },
    ]) {
      const res = response();
      await peerPush(request(body), res);
      assert.equal(res.statusCode, 400);
    }
    assert.equal(mock.authCalls, 0);
    assert.deepEqual(mock.records.pushLimits, {});
  });

  it("keeps request accounting stable across App Check token refreshes", async () => {
    let sends = 0;
    const mock = fixture(async () => { sends++; });
    globalThis.__fpPeerPushMock = mock;
    const registration = {
      action: "register",
      route: digest("route"),
      owner: digest("owner"),
      token: "token_".repeat(30),
    };
    for (let i = 0; i < 90; i++) {
      const res = response();
      await peerPush(request(registration, `app-check-${i}`), res);
      assert.equal(res.statusCode, 204);
    }
    const limited = response();
    await peerPush(request(registration, "app-check-refresh"), limited);
    assert.equal(limited.statusCode, 429);
    assert.equal(sends, 90);
    assert.equal(Object.keys(mock.records.pushLimits).length, 90);
    assert.equal(Object.keys(mock.records.pushRouteLimits).length, 1);
    assert.equal(mock.records.pushRouteLimits[digest("owner/v1\n" + registration.route + "\n" + registration.owner)].count, 90);
  });

  it("never charges sender or impostor traffic to a route owner's management quota", async () => {
    const mock = fixture(async () => {});
    globalThis.__fpPeerPushMock = mock;
    const route = digest("victim-route");
    const owner = digest("victim-owner");
    const registration = { action: "register", route, owner, token: "token_".repeat(30) };
    const registered = response();
    await peerPush(request(registration, "owner-app-check"), registered);
    assert.equal(registered.statusCode, 204);

    // One paired sender floods the destination, refreshing App Check to dodge its caller quota.
    const statuses = [];
    for (let i = 0; i < 90; i++) {
      const res = response();
      await peerPush(request({ action: "notify", route, box: "a".repeat(96) }, `sender-${i}`), res);
      statuses.push(res.statusCode);
    }
    assert.equal(statuses.filter(code => code === 204).length, 60);
    // Someone who knows the route but not its owner credential cannot spend the owner's bucket either.
    for (let i = 0; i < 90; i++) {
      const res = response();
      await peerPush(request({ ...registration, owner: digest(`impostor-${i}`) }, `impostor-${i}`), res);
      assert.equal(res.statusCode, 403);
    }

    for (const body of [registration, { action: "revoke", route, owner }, registration]) {
      const res = response();
      await peerPush(request(body, "owner-app-check-refresh"), res);
      assert.equal(res.statusCode, 204);
    }
    const ownerBucket = mock.records.pushRouteLimits[digest("owner/v1\n" + route + "\n" + owner)];
    assert.equal(ownerBucket.count, 4);
    assert.equal(mock.records.pushRouteLimits[digest(route)], undefined);
  });

  it("budgets sends per directional pair, so one flooding sender never starves another peer's taps", async () => {
    // Routes are HKDF outputs of one pair's X25519 secret, salted by the recipient: only that sender and
    // that recipient can name a route, so the per-destination budget is already a per-sender budget.
    const sent = [];
    const mock = fixture(async message => { sent.push(message.data.route); });
    globalThis.__fpPeerPushMock = mock;
    const token = "token_".repeat(30);
    const fromFlooder = digest("route flooder->recipient");
    const fromFriend = digest("route friend->recipient");
    for (const [route, owner] of [[fromFlooder, digest("owner one")], [fromFriend, digest("owner two")]]) {
      const res = response();
      await peerPush(request({ action: "register", route, owner, token }, "recipient-app-check"), res);
      assert.equal(res.statusCode, 204);
    }
    sent.length = 0;
    const flood = [];
    for (let i = 0; i < 90; i++) {
      const res = response();
      await peerPush(request({ action: "notify", route: fromFlooder, box: "a".repeat(96) }, `flooder-${i}`), res);
      flood.push(res.statusCode);
    }
    assert.equal(flood.filter(code => code === 204).length, 60);
    assert.ok(flood.slice(60).every(code => code === 429));
    for (let i = 0; i < 60; i++) {
      const res = response();
      await peerPush(request({ action: "notify", route: fromFriend, box: "b".repeat(96) }, "friend-app-check"), res);
      assert.equal(res.statusCode, 204);
    }
    assert.equal(sent.filter(route => route === fromFriend).length, 60);
  });

  it("bounds concurrent endpoint capacity", () => {
    assert.equal(peerPush.options.maxInstances, 4);
    assert.equal(peerPush.options.concurrency, 12);
    assert.equal(peerPush.options.timeoutSeconds, 20);
    assert.equal(peerPush.options.memory, "256MiB");
  });
});
