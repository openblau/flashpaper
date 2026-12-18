import { DurableObject } from "cloudflare:workers";

const verifier = "https://us-central1-flashpaper-app.cloudfunctions.net/peerPush";
const reject = status => new Response(null, {status});
export default {
  async fetch(request, env, ctx) {
    if (new URL(request.url).pathname !== "/v1" || request.method !== "GET" ||
        request.headers.get("Upgrade")?.toLowerCase() !== "websocket") return reject(404);
    const value = name => request.headers.get(name) ?? "";
    const route = value("X-Route"), owner = value("X-Owner"), peer = value("X-Peer");
    const apple = value("X-Firebase-AppCheck"), bearer = value("Authorization");
    if (![route, owner, peer].every(s => /^[\w-]{43}$/.test(s)) || !!apple === !!bearer) return reject(401);
    // Verify the receiver-owned registration at the existing push service. The room
    // never sees credentials, device tokens, route values, group IDs or filenames.
    const proof = await fetch(verifier, {
      method: "POST", redirect: "manual",
      headers: { "Content-Type": "application/json",
        ...(apple ? { "X-Firebase-AppCheck": apple } : { Authorization: bearer }) },
      body: JSON.stringify({action:"stream", route, owner, peer}),
    });
    if (!proof.ok) return reject(proof.status >= 400 ? proof.status : 502);
    const {room, side} = await proof.json();
    if (!/^[\w-]{43}$/.test(room) || !["a", "b"].includes(side)) return reject(403);
    return ctx.exports.Live.getByName(room).fetch("https://live/" + side, {headers:{Upgrade:"websocket"}});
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
    const other = this.other(state.side);
    if (!other) { socket.send("wait"); return; }
    if (Date.now() >= other.deserializeAttachment().expires) {
      other.close(4001, "Session expired");
      socket.send("wait");
      return;
    }
    socket.serializeAttachment(state);
    other.send(data);
  }

  webSocketClose(socket) {
    const {side} = socket.deserializeAttachment();
    socket.close(1000);
    if (!this.ctx.getWebSockets(side).some(s => s !== socket && s.readyState === 1)) this.other(side)?.send("wait");
  }

  webSocketError(socket) { this.webSocketClose(socket); }
}
