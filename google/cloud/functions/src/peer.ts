import { createHash } from "node:crypto";
import type { Message } from "firebase-admin/messaging";

// A route is a one-way capability derived locally by two verified phones.
// Never accept a caller-supplied FCM target, title or URL on the send path.
export type RequestBody =
  | { action: "register"; route: string; owner: string; token: string }
  | { action: "revoke"; route: string; owner: string }
  | { action: "notify" | "group"; route: string; box: string };

export class Rejected extends Error {
  readonly status: number;
  constructor(status: number) { super("Rejected push request"); this.status = status; }
}

export function digest(value: string): string {
  return createHash("sha256").update(value).digest("base64url");
}

export function key(value: unknown): value is string {
  return typeof value === "string" && /^[A-Za-z0-9_-]{43}$/.test(value)
    && Buffer.from(value, "base64url").toString("base64url") === value;
}

export function parseBody(input: unknown): RequestBody {
  if (!input || typeof input !== "object" || Array.isArray(input)) throw new Rejected(400);
  const { action, route, owner, token, box } = input as Record<string, unknown>;
  const fields = Object.keys(input).length;
  if (!key(route)) throw new Rejected(400);
  if ((action === "notify" || action === "group") && fields === 3 && typeof box === "string"
      && /^[A-Za-z0-9_-]{64,256}$/.test(box) && Buffer.from(box, "base64url").toString("base64url") === box) {
    return { action, route, box };
  }
  if (!key(owner) || owner === route) throw new Rejected(400);
  if (action === "revoke" && fields === 3) return { action, route, owner };
  if (action === "register" && fields === 4 && typeof token === "string" && /^[a-zA-Z0-9_:.-]{64,512}$/.test(token)) {
    return { action, route, owner, token };
  }
  throw new Rejected(400);
}

export function streamSession(input: unknown, incoming: Route | undefined, outgoing: Route | undefined, now: number) {
  const { action, route, owner, peer } = input as Record<string, unknown>;
  if (action !== "stream" || Object.keys(input as object).length !== 4 ||
      !key(route) || !key(peer) || peer === route || !key(owner)) throw new Rejected(400);
  if (!incoming || !outgoing || incoming.expiresAt.getTime() <= now || outgoing.expiresAt.getTime() <= now ||
      incoming.ownerHash !== digest(owner)) throw new Rejected(403);
  return { room: digest("live/v1/" + [route, peer].sort().join("/")), side: route < peer ? "a" : "b" };
}

export interface Route {
  ownerHash: string;
  token: string;
  expiresAt: Date;
  window: number;
  count: number;
}

export function transition(input: RequestBody, current: Route | undefined, now: number): Route | null {
  if ("box" in input) {
    if (!current || current.expiresAt.getTime() <= now) throw new Rejected(404);
    const window = Math.floor(now / 60_000);
    const count = current.window === window ? current.count + 1 : 1;
    if (count > 12) throw new Rejected(429);
    return { ...current, count, window };
  }
  const ownerHash = digest(input.owner);
  if (current && ownerHash !== current.ownerHash) throw new Rejected(403);
  if (input.action === "revoke") return null;
  return {
    token: input.token, ownerHash, expiresAt: new Date(now + 30 * 86400_000),
    count: current?.count ?? 0, window: current?.window ?? 0,
  };
}

export function peerMessage(input: Extract<RequestBody, {box: string}>, token: string, now: number): Message {
  // A group handshake needs both phones to process the change. The system alert lets
  // the recipient open the app when iOS defers background delivery. No custom text.
  const group = input.action === "group";
  return {
    token,
    data: { type: "peer_sync_v1", route: input.route, box: input.box },
    android: { priority: "high", ttl: 86400_000 },
    apns: {
      headers: {
        "apns-priority": group ? "10" : "5", "apns-push-type": group ? "alert" : "background",
        "apns-expiration": String(Math.floor(now / 1000) + 86400),
      },
      payload: { aps: group ? {
        contentAvailable: true,
        alert: { title: "Flashpaper", body: "Open My Groups to check a paired phone’s update." },
        threadId: "phone-groups",
      } : { contentAvailable: true } },
    },
  };
}
