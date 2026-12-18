import { test } from "node:test";
import assert from "node:assert/strict";
import { registerHooks } from "node:module";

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

test("the relay requires both routes and a single app proof", async () => {
  const url = "https://test.invalid/v1";
  assert.equal((await worker.fetch(new Request(url))).status, 404);
  const headers = { Upgrade: "websocket", "X-Route": "a".repeat(43), "X-Peer": "b".repeat(43),
    "X-Owner": "c".repeat(43) };
  assert.equal((await worker.fetch(new Request(url, {headers}))).status, 401);
  headers.Authorization = "Bearer test";
  headers["X-Firebase-AppCheck"] = "test";
  assert.equal((await worker.fetch(new Request(url, {headers}))).status, 401);
});

test("verification never follows a redirect or sends credentials to the room", async t => {
  const url = "https://test.invalid/v1";
  const request = new Request(url, {headers:{ Upgrade: "websocket", Authorization: "Bearer test",
    "X-Route": "a".repeat(43), "X-Peer": "b".repeat(43), "X-Owner": "c".repeat(43) }});
  let response = new Response(null, {status:302});
  t.mock.method(globalThis, "fetch", async (endpoint, init) => {
    assert.equal(init.redirect, "manual");
    assert.equal(init.headers.Authorization, "Bearer test");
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
