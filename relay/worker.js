import { DurableObject } from "cloudflare:workers";

const productionProject = "flashpaper-app";
const projectPattern = /^[a-z][a-z0-9-]{4,28}[a-z0-9]$/;
// The verifier host and path are fixed. Only the deploying Firebase project ID
// varies, so a staging relay redeems tickets at its own project's peerPush.
export function verifierFor(env) {
  const project = env?.PEER_PUSH_PROJECT ?? productionProject;
  if (typeof project !== "string" || !projectPattern.test(project)) return null;
  return `https://us-central1-${project}.cloudfunctions.net/peerPush`;
}
const reject = status => new Response(null, {status});
const forbiddenHeaders = ["authorization", "x-firebase-appcheck", "x-owner", "x-route", "x-peer"];
const keyPattern = /^[\w-]{43}$/;
function connectRoom(session, ctx) {
  const { room, side } = session ?? {};
  if (typeof room !== "string" || !keyPattern.test(room) || !["a", "b"].includes(side)) return reject(403);
  return ctx.exports.Live.getByName(room).fetch("https://live/" + side, {headers:{Upgrade:"websocket"}});
}

export default {
  async fetch(request, env, ctx) {
    if (new URL(request.url).pathname !== "/v1" || request.method !== "GET" ||
        request.headers.get("Upgrade")?.toLowerCase() !== "websocket") return reject(404);
    const verifier = verifierFor(env);
    if (!verifier) return reject(503);
    const ticketHeader = request.headers.get("X-Stream-Ticket") ?? "";
    const legacyGrace = env?.LEGACY_RELAY_GRACE === "1" && !ticketHeader;
    if (!legacyGrace && forbiddenHeaders.some(name => request.headers.has(name))) return reject(400);
    let ticket = ticketHeader;
    if (legacyGrace) {
      // Optional rolling-upgrade grace path ONLY for un-updated clients while the new build rolls out.
      const route = request.headers.get("X-Route") ?? "";
      const owner = request.headers.get("X-Owner") ?? "";
      const peer = request.headers.get("X-Peer") ?? "";
      const appCheck = request.headers.get("X-Firebase-AppCheck");
      const auth = request.headers.get("Authorization");
      if (!keyPattern.test(route) || !keyPattern.test(owner) || !keyPattern.test(peer) ||
          route === peer || Boolean(appCheck) === Boolean(auth)) return reject(401);
      const headers = { "Content-Type": "application/json" };
      if (appCheck) headers["X-Firebase-AppCheck"] = appCheck;
      if (auth) headers.Authorization = auth;
      const minted = await fetch(verifier, {
        method: "POST", redirect: "manual", headers,
        body: JSON.stringify({ action: "stream", route, owner, peer }),
      });
      if (!minted.ok) return reject(minted.status >= 400 ? minted.status : 502);
      const payload = await minted.json();
      // During rollout the previous verifier returns the authorized room directly.
      // Only accept that response from the fixed verifier on the opt-in legacy path.
      if (payload?.ticket === undefined) return connectRoom(payload, ctx);
      ticket = typeof payload.ticket === "string" ? payload.ticket : "";
    }
    if (!keyPattern.test(ticket)) return reject(401);
    // Redeem the single-use stream ticket at the push service. The relay never
    // receives user JWTs, App Check tokens, route owner secrets, or route IDs.
    const proof = await fetch(verifier, {
      method: "POST", redirect: "manual",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({action:"redeem", ticket}),
    });
    if (!proof.ok) return reject(proof.status >= 400 ? proof.status : 502);
    return connectRoom(await proof.json(), ctx);
  }
};

// One object per verified pair. Hibernation attachments hold counters only.
// There is no bucket, queue, media database or offline buffer on the server.
export class Live extends DurableObject {
  fetch(request) {
    const side = new URL(request.url).pathname.slice(1);
    const [client, socket] = Object.values(new WebSocketPair());
    for (const old of this.ctx.getWebSockets(side)) old.close(4000, "Replaced");
    this.ctx.acceptWebSocket(socket, [side]);
    socket.serializeAttachment({side, bytes:0, frames:0, expires:Date.now()+30*60*1000});
    const other = this.other(side);
    if (other) {
      other.send("ready");
      socket.send("ready");
    }
    return new Response(null, {status:101, webSocket:client});
  }

  other(side) {
    return this.ctx.getWebSockets(side === "a" ? "b" : "a").find(s => s.readyState === 1);
  }

  webSocketMessage(socket, data) {
    const state = socket.deserializeAttachment();
    if (!(data instanceof ArrayBuffer) || data.byteLength > 262272 || data.byteLength < 86 ||
        ++state.frames > 8192 || (state.bytes += data.byteLength) > 256*1024*1024 || Date.now() >= state.expires) {
      socket.close(4001, "Session limit");
      return;
    }
    socket.serializeAttachment(state);
    const other = this.other(state.side);
    if (!other) { socket.send("wait"); return; }
    if (Date.now() >= other.deserializeAttachment().expires) {
      other.close(4001, "Session expired");
      socket.send("wait");
      return;
    }
    other.send(data);
  }

  webSocketClose(socket) {
    const {side} = socket.deserializeAttachment();
    socket.close(1000);
    if (!this.ctx.getWebSockets(side).some(s => s !== socket && s.readyState === 1)) this.other(side)?.send("wait");
  }

  webSocketError(socket) { this.webSocketClose(socket); }
}
