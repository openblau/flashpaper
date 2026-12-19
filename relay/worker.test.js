import { test } from "node:test";
import assert from "node:assert/strict";
import { registerHooks } from "node:module";
import { readFile } from "node:fs/promises";

const hooks = registerHooks({
  resolve(id, context, next) {
    if (id === "cloudflare:workers") {
      return { shortCircuit: true, url: "data:text/javascript,export class DurableObject {}" };
    }
    return next(id, context);
  }
});
const { default: worker, Live } = await import("./worker.js");
hooks.deregister();

test("the relay requires a single-use stream ticket and rejects any credentials", async () => {
  const url = "https://test.invalid/v1";
  assert.equal((await worker.fetch(new Request(url))).status, 404);
  const ticket = "a".repeat(43);
  assert.equal((await worker.fetch(new Request(url, {headers: {Upgrade: "websocket"}}))).status, 401);
  assert.equal((await worker.fetch(new Request(url, {headers: {Upgrade: "websocket", "X-Stream-Ticket": "short"}}))).status, 401);
  for (const forbidden of [
    { Authorization: "Bearer test" },
    { "X-Firebase-AppCheck": "test" },
    { "X-Owner": "b".repeat(43) },
    { "X-Route": "c".repeat(43) },
    { "X-Peer": "d".repeat(43) },
  ]) {
    assert.equal((await worker.fetch(new Request(url, {
      headers: { Upgrade: "websocket", "X-Stream-Ticket": ticket, ...forbidden },
    }))).status, 400);
  }
});

test("verification redeems the ticket without redirects or user credentials", async t => {
  const url = "https://test.invalid/v1";
  const ticket = "a".repeat(43);
  const request = new Request(url, {headers: { Upgrade: "websocket", "X-Stream-Ticket": ticket }});
  let response = new Response(null, {status:302});
  t.mock.method(globalThis, "fetch", async (endpoint, init) => {
    assert.equal(init.redirect, "manual");
    assert.equal(init.headers.Authorization, undefined);
    assert.equal(init.headers["X-Firebase-AppCheck"], undefined);
    assert.deepEqual(JSON.parse(init.body), { action: "redeem", ticket });
    return response;
  });
  assert.equal((await worker.fetch(request)).status, 502);
  response = new Response(null, {status:403});
  assert.equal((await worker.fetch(request)).status, 403);
  response = Response.json({room:"d".repeat(43), side:"a"});
  const ctx = {exports:{Live:{getByName(name) {
    assert.equal(name, "d".repeat(43));
    return {fetch(path, options) {
      assert.equal(path, "https://live/a");
      assert.deepEqual(options.headers, {Upgrade:"websocket"});
      return "authorized";
    }};
  }}}};
  assert.equal(await worker.fetch(request, {}, ctx), "authorized");
});

test("optional LEGACY_RELAY_GRACE allows un-updated clients during rolling upgrade only when explicitly enabled", async t => {
  const url = "https://test.invalid/v1";
  const ticket = "t".repeat(43);
  const request = new Request(url, {headers: {
    Upgrade: "websocket",
    "X-Firebase-AppCheck": "legacy-token",
    "X-Route": "a".repeat(43),
    "X-Owner": "b".repeat(43),
    "X-Peer": "c".repeat(43),
  }});
  assert.equal((await worker.fetch(request, {}, {})).status, 400);
  let calls = 0;
  t.mock.method(globalThis, "fetch", async (_endpoint, init) => {
    calls++;
    const body = JSON.parse(init.body);
    if (calls === 1) {
      assert.equal(body.action, "stream");
      assert.equal(init.headers["X-Firebase-AppCheck"], "legacy-token");
      return Response.json({ ticket });
    }
    assert.deepEqual(body, { action: "redeem", ticket });
    assert.equal(init.headers["X-Firebase-AppCheck"], undefined);
    return Response.json({ room: "d".repeat(43), side: "b" });
  });
  const ctx = {exports:{Live:{getByName: () => ({fetch: () => "grace-ok"})}}};
  assert.equal(await worker.fetch(request, { LEGACY_RELAY_GRACE: "1" }, ctx), "grace-ok");
  assert.equal(calls, 2);
});

test("only bounded binary frames are sent to the opposite online side", () => {
  const live = new Live();
  let other;
  live.ctx = {getWebSockets: side => side === "b" && other ? [other] : []};
  const state = {side:"a", expires:Date.now()+10000, frames:0, bytes:0};
  const sent = [];
  const socket = { send: message => sent.push(message), close: code => sent.push(code),
    deserializeAttachment: () => state, serializeAttachment: () => {} };
  const chunk = new ArrayBuffer(131072 + 86);
  live.webSocketMessage(socket, chunk);
  assert.deepEqual(sent, ["wait"]);
  other = {...socket, readyState:1};
  live.webSocketMessage(socket, chunk);
  assert.equal(sent.pop(), chunk);
  for (const invalid of ["unsealed", new ArrayBuffer(85), new ArrayBuffer(262273)]) {
    live.webSocketMessage(socket, invalid);
    assert.equal(sent.pop(), 4001);
  }
  state.frames = 8192;
  live.webSocketMessage(socket, chunk);
  assert.equal(sent.pop(), 4001);
});

test("build 29 keeps working on both platforms while the verifier rolls out", async t => {
  const room = "r".repeat(43);
  const env = { LEGACY_RELAY_GRACE: "1" };
  const ctx = { exports: { Live: { getByName(name) {
    assert.equal(name, room);
    return { fetch(url, init) {
      assert.equal(url, "https://live/a");
      assert.deepEqual(init.headers, { Upgrade: "websocket" });
      return "connected";
    }};
  }}}};
  let session;
  t.mock.method(globalThis, "fetch", async (endpoint, init) => {
    assert.equal(endpoint, "https://us-central1-flashpaper-app.cloudfunctions.net/peerPush");
    assert.equal(init.redirect, "manual");
    assert.equal(JSON.parse(init.body).action, "stream");
    return Response.json(session);
  });
  for (const auth of [{Authorization:"Bearer test"}, {"X-Firebase-AppCheck":"test"}]) {
    const request = new Request("https://test.invalid/v1", { headers: {
      Upgrade: "websocket", "X-Route": "a".repeat(43), "X-Owner": "b".repeat(43),
      "X-Peer": "c".repeat(43), ...auth,
    }});
    session = {room, side:"a"};
    assert.equal(await worker.fetch(request, env, ctx), "connected");
    assert.equal((await worker.fetch(request, {}, ctx)).status, 400);
    session = {room: "bad", side:"a"};
    assert.equal((await worker.fetch(request, env, ctx)).status, 403);
    session = {room, side:"unexpected"};
    assert.equal((await worker.fetch(request, env, ctx)).status, 403);
    session = {room, side:"a", ticket:"invalid"};
    assert.equal((await worker.fetch(request, env, ctx)).status, 401);
  }
});

test("waiting and expired-peer frames still persist per-connection usage", () => {
  const live = new Live();
  let other;
  live.ctx = {getWebSockets: side => side === "b" && other ? [other] : []};
  let stored = {side:"a", expires:Date.now()+10000, frames:0, bytes:0};
  const sent = [];
  const socket = {
    send: message => sent.push(message),
    close: code => sent.push(code),
    deserializeAttachment: () => ({...stored}),
    serializeAttachment: state => { stored = {...state}; },
  };
  const chunk = new ArrayBuffer(86);
  live.webSocketMessage(socket, chunk);
  assert.deepEqual(sent, ["wait"]);
  assert.equal(stored.frames, 1);
  assert.equal(stored.bytes, chunk.byteLength);

  other = {readyState:1, send: message => sent.push(message), deserializeAttachment: () => ({expires:Date.now()+10000})};
  live.webSocketMessage(socket, chunk);
  assert.equal(sent.at(-1), chunk);
  assert.equal(stored.frames, 2);
  assert.equal(stored.bytes, chunk.byteLength * 2);
});

test("same-side replacement preserves readiness and later closure notifies the peer", t => {
  const originalPair = globalThis.WebSocketPair;
  const originalResponse = globalThis.Response;
  t.after(() => {
    if (originalPair === undefined) delete globalThis.WebSocketPair;
    else globalThis.WebSocketPair = originalPair;
    globalThis.Response = originalResponse;
  });
  globalThis.WebSocketPair = class {
    constructor() { this.client = {}; this.server = {}; }
  };
  globalThis.Response = class {
    constructor(body, init) { this.body = body; Object.assign(this, init); }
  };

  const live = new Live();
  const sockets = {a:[], b:[]};
  const sent = {a:[], b:[]};
  function install(socket, side) {
    socket.readyState = 1;
    socket.send = message => sent[side].push(message);
    socket.close = code => {
      socket.readyState = 3;
      sockets[side] = sockets[side].filter(candidate => candidate !== socket);
      sent[side].push(code);
    };
    socket.serializeAttachment = state => { socket.state = state; };
    socket.deserializeAttachment = () => socket.state;
    return socket;
  }
  const old = install({state:{side:"a"}}, "a");
  const peer = install({state:{side:"b"}}, "b");
  sockets.a.push(old);
  sockets.b.push(peer);
  live.ctx = {
    getWebSockets: side => sockets[side],
    acceptWebSocket(socket, [side]) { sockets[side].push(install(socket, side)); },
  };

  assert.equal(live.fetch(new Request("https://live/a")).status, 101);
  const replacement = sockets.a.at(-1);
  assert.deepEqual(sent.a, [4000, "ready"]);
  assert.deepEqual(sent.b, ["ready"]);
  assert.equal(replacement.state.side, "a");

  live.webSocketClose(old);
  assert.deepEqual(sent.b, ["ready"], "an old connection's close event must not disconnect its replacement");
  live.webSocketClose(replacement);
  assert.deepEqual(sent.b, ["ready", "wait"]);
});

test("each deployment redeems tickets only at its own project's fixed peerPush verifier", async t => {
  const ticket = "a".repeat(43);
  const request = () => new Request("https://test.invalid/v1", {headers: { Upgrade: "websocket", "X-Stream-Ticket": ticket }});
  const endpoints = [];
  t.mock.method(globalThis, "fetch", async endpoint => {
    endpoints.push(endpoint);
    return new Response(null, {status:403});
  });
  assert.equal((await worker.fetch(request(), {})).status, 403);
  assert.equal((await worker.fetch(request(), {PEER_PUSH_PROJECT: "flashpaper-staging"})).status, 403);
  assert.deepEqual(endpoints, [
    "https://us-central1-flashpaper-app.cloudfunctions.net/peerPush",
    "https://us-central1-flashpaper-staging.cloudfunctions.net/peerPush",
  ]);
  for (const project of ["", "attacker.example/x", "https://attacker.example", "Flashpaper-App", "a", 7, "x".repeat(31)]) {
    assert.equal((await worker.fetch(request(), {PEER_PUSH_PROJECT: project})).status, 503, String(project));
  }
  assert.equal(endpoints.length, 2);
  const config = await readFile(new URL("./cloudflare.config.ts", import.meta.url), "utf8");
  assert.match(config, /PEER_PUSH_PROJECT: bindings\.text\(process\.env\.FLASHPAPER_PROJECT_ID \|\| "flashpaper-app"\)/);
});
