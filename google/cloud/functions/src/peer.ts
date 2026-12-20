import { createHash } from "node:crypto";
import type { Message } from "firebase-admin/messaging";

// A route is a one-way capability derived locally by two verified phones.
// Never accept a caller-supplied FCM target, title or URL on the send path.
export type RequestBody =
  | { action: "register"; route: string; owner: string; token: string }
  | { action: "revoke"; route: string; owner: string }
  | { action: "notify" | "group" | "silent"; route: string; box: string };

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

const INVALID_TOKEN_CODES = new Set([
  "UNREGISTERED",
  "INVALID_ARGUMENT",
  "messaging/registration-token-not-registered",
  "messaging/invalid-registration-token",
]);

export function isInvalidTokenCode(code: unknown): boolean {
  return typeof code === "string" && INVALID_TOKEN_CODES.has(code);
}

export function parseBody(input: unknown): RequestBody {
  if (!input || typeof input !== "object" || Array.isArray(input)) throw new Rejected(400);
  const { action, route, owner, token, box } = input as Record<string, unknown>;
  const fields = Object.keys(input).length;
  if (!key(route)) throw new Rejected(400);
  if ((action === "notify" || action === "group" || action === "silent") && fields === 3 && typeof box === "string"
      && /^[A-Za-z0-9_-]{64,512}$/.test(box) && Buffer.from(box, "base64url").toString("base64url") === box) {
    return { action, route, box };
  }
  if (!key(owner) || owner === route) throw new Rejected(400);
  if (action === "revoke" && fields === 3) return { action, route, owner };
  if (action === "register" && fields === 4 && typeof token === "string" && /^[a-zA-Z0-9_:.-]{64,512}$/.test(token)) {
    return { action, route, owner, token };
  }
  throw new Rejected(400);
}

export interface Route {
  ownerHash: string;
  token: string;
  expiresAt: Date;
  window: number;
  count: number;
}

export const MAX_PUSHES_PER_MINUTE = 60;

export function transition(input: RequestBody, current: Route | undefined, now: number): Route | null {
  if ("box" in input) {
    if (!current || current.expiresAt.getTime() <= now) throw new Rejected(404);
    const window = Math.floor(now / 60_000);
    const count = current.window === window ? current.count + 1 : 1;
    if (count > MAX_PUSHES_PER_MINUTE) throw new Rejected(429);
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
  // User-visible taps, media hints (`notify`), and group handshakes (`group`) must use alert-priority
  // APNs so iOS never throttles or drops bursts in Low Power Mode. Generic privacy-safe copy only —
  // never put sender names or titles on the wire. Silent maintenance (`silent`, e.g. key rotation)
  // stays background-only so it never surfaces a user-visible alert.
  const silent = input.action === "silent";
  const group = input.action === "group";
  const aps = silent
    ? { contentAvailable: true }
    : group
      ? {
          contentAvailable: true,
          sound: "default",
          alert: { title: "Flashpaper", body: "Open My Groups to check a paired phone’s update." },
          threadId: "phone-groups",
        }
      : {
          contentAvailable: true,
          sound: "default",
          alert: { title: "Flashpaper", body: "New Flash" },
          threadId: "flashpaper-peer",
        };
  return {
    token,
    data: { type: "peer_sync_v1", route: input.route, box: input.box },
    android: { priority: "high", ttl: 86400_000 },
    apns: {
      headers: {
        "apns-priority": silent ? "5" : "10",
        "apns-push-type": silent ? "background" : "alert",
        "apns-expiration": String(Math.floor(now / 1000) + 86400),
      },
      payload: { aps },
    },
  };
}
