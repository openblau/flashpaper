import { digest, key, Rejected } from "./peer.js";

// A room lets the phones of one group find each other while the owner's phone is off.
// It holds one sealed card per phone and one sealed key grant per invitation. Only the phones
// can open them: this file never sees a name, public key, push route, group ID or title.
export const ROOM_LIFETIME_MS = 60 * 86400_000;
export const INVITE_LIFETIME_MS = 86400_000;
export const MAX_CARDS = 128;
const RENEW_AFTER_MS = 86400_000;

export interface Card { owner: string; box: string; at: number; grant?: string }
/** `epoch` counts key changes. An invitation only works while it holds the key of the current epoch. */
export interface Room { admin: string; version: number; epoch: number; cards: Record<string, Card>; expiresAt: Date }
export interface Invite {
  room: string;
  grant: string;
  epoch: number;
  standing: boolean;
  /** Hash of the push route that older apps redeem. It is deleted together with the first use. */
  route?: string;
  /** The card that used a single-use invitation, so a lost reply can be asked for again. */
  claimed?: string;
  expiresAt: Date;
}

export type RoomRequest =
  | { action: "open"; room: string; admin: string; card: string; owner: string; box: string }
  | { action: "invite"; room: string; admin: string; invite: string; box: string; route?: string }
  | { action: "revoke"; room: string; admin: string; invite: string }
  | { action: "join"; invite: string; card: string; owner: string; box: string }
  | { action: "read"; room: string; card: string; owner: string; version?: number }
  | { action: "write"; room: string; card: string; owner: string; box: string }
  | { action: "leave"; room: string; card: string; owner: string }
  | { action: "rekey"; room: string; admin: string; version: number; drop: string[]; grants: Record<string, string> }
  | { action: "close"; room: string; admin: string };

function sealed(value: unknown): value is string {
  return typeof value === "string" && /^[A-Za-z0-9_-]{64,512}$/.test(value)
    && Buffer.from(value, "base64url").toString("base64url") === value;
}

const version = (value: unknown): value is number => Number.isSafeInteger(value) && (value as number) >= 0;

export function parseRoomRequest(input: unknown): RoomRequest {
  if (!input || typeof input !== "object" || Array.isArray(input)) throw new Rejected(400);
  const body = input as Record<string, unknown>;
  const fields = Object.keys(body).sort().join();
  const keys = (...names: string[]) => names.every(name => key(body[name]));
  const valid = (() => {
    switch (body.action) {
      case "open": return fields === "action,admin,box,card,owner,room" && keys("room", "admin", "card", "owner") && sealed(body.box);
      case "invite": return (fields === "action,admin,box,invite,room" || (fields === "action,admin,box,invite,room,route" && keys("route")))
        && keys("room", "admin", "invite") && sealed(body.box);
      case "revoke": return fields === "action,admin,invite,room" && keys("room", "admin", "invite");
      case "join": return fields === "action,box,card,invite,owner" && keys("invite", "card", "owner") && sealed(body.box);
      case "read": return (fields === "action,card,owner,room" || (fields === "action,card,owner,room,version" && version(body.version)))
        && keys("room", "card", "owner");
      case "write": return fields === "action,box,card,owner,room" && keys("room", "card", "owner") && sealed(body.box);
      case "leave": return fields === "action,card,owner,room" && keys("room", "card", "owner");
      case "rekey": {
        const { drop, grants } = body;
        return fields === "action,admin,drop,grants,room,version" && keys("room", "admin") && version(body.version)
          && Array.isArray(drop) && drop.length <= MAX_CARDS && drop.every(key)
          && !!grants && typeof grants === "object" && !Array.isArray(grants)
          && Object.keys(grants).length <= MAX_CARDS
          && Object.entries(grants).every(([card, box]) => key(card) && sealed(box));
      }
      case "close": return fields === "action,admin,room" && keys("room", "admin");
      default: return false;
    }
  })();
  if (!valid) throw new Rejected(400);
  return body as RoomRequest;
}

export interface RoomReply { version: number; cards: Record<string, { box: string; at: number }>; grant?: string }

/** What a phone may see: every sealed card, and only its own key grant. */
export function reply(room: Room, card: string, grant = room.cards[card]?.grant): RoomReply {
  const cards = Object.fromEntries(Object.entries(room.cards).map(([id, { box, at }]) => [id, { box, at }]));
  return { version: room.version, cards, ...(grant ? { grant } : {}) };
}

function live<T extends { expiresAt: Date }>(value: T | undefined, now: number): T | undefined {
  return value && value.expiresAt.getTime() > now ? value : undefined;
}

function administered(room: Room | undefined, admin: string): Room {
  if (!room) throw new Rejected(404);
  if (room.admin !== digest(admin)) throw new Rejected(403);
  return room;
}

function held(room: Room | undefined, card: string, owner: string): Room {
  if (!room) throw new Rejected(404);
  const mine = Object.hasOwn(room.cards, card) ? room.cards[card] : undefined;
  // 410 tells a phone that the owner removed it. A room that is simply gone answers 404.
  if (!mine) throw new Rejected(410);
  if (mine.owner !== digest(owner)) throw new Rejected(403);
  return room;
}

function next(room: Room, cards: Record<string, Card>, now: number): Room {
  if (Object.keys(cards).length > MAX_CARDS) throw new Rejected(409);
  return { ...room, cards, version: room.version + 1, expiresAt: new Date(now + ROOM_LIFETIME_MS) };
}

export function openRoom(request: Extract<RoomRequest, { action: "open" }>, stored: Room | undefined, now: number): Room {
  const room = live(stored, now);
  const card = { owner: digest(request.owner), box: request.box, at: now };
  if (!room) {
    return { admin: digest(request.admin), version: 1, epoch: 0, cards: { [request.card]: card }, expiresAt: new Date(now + ROOM_LIFETIME_MS) };
  }
  administered(room, request.admin);
  const old = Object.hasOwn(room.cards, request.card) ? room.cards[request.card] : undefined;
  if (old && old.owner !== card.owner) throw new Rejected(403);
  if (old?.box === card.box) return room;
  return next(room, { ...room.cards, [request.card]: { ...card, at: old?.at ?? now } }, now);
}

/** Issuing the same invitation again only replaces its key. A used link stays used and never lives longer. */
export function makeInvite(request: Extract<RoomRequest, { action: "invite" }>, storedRoom: Room | undefined,
                           stored: Invite | undefined, now: number): Invite {
  const { epoch } = administered(live(storedRoom, now), request.admin);
  const room = digest(request.room);
  const old = live(stored, now);
  if (old && (old.room !== room || old.standing !== !request.route)) throw new Rejected(403);
  if (!request.route) return { room, grant: request.box, epoch, standing: true, expiresAt: new Date(now + ROOM_LIFETIME_MS) };
  return {
    room, grant: request.box, epoch, standing: false, route: digest(request.route),
    ...(old?.claimed ? { claimed: old.claimed } : {}),
    expiresAt: old?.expiresAt ?? new Date(now + INVITE_LIFETIME_MS),
  };
}

/** Redeems an invitation. One link admits one phone, and only that phone can repeat the request. */
export function joinRoom(request: Extract<RoomRequest, { action: "join" }>, storedInvite: Invite | undefined,
                         storedRoom: Room | undefined, now: number): { room: Room; invite: Invite; grant: string } {
  const invite = live(storedInvite, now);
  if (!invite) throw new Rejected(storedInvite ? 410 : 404);
  const claimant = digest(request.card + "\n" + request.owner);
  if (!invite.standing && invite.claimed && invite.claimed !== claimant) throw new Rejected(410);
  const room = live(storedRoom, now);
  if (!room) throw new Rejected(410);
  // The owner changed the key and has not renewed this invitation yet, so its key opens nothing.
  if (invite.epoch !== room.epoch && !Object.hasOwn(room.cards, request.card)) throw new Rejected(409);
  const owner = digest(request.owner);
  const old = Object.hasOwn(room.cards, request.card) ? room.cards[request.card] : undefined;
  if (old && old.owner !== owner) throw new Rejected(403);
  // Repeating a used link must not bring back a phone that the owner has removed since.
  if (!old && invite.claimed === claimant) throw new Rejected(410);
  // The grant from the invitation is current unless the key changed after this phone joined.
  const grant = old?.grant ?? invite.grant;
  const joined = old?.box === request.box ? room
    : next(room, { ...room.cards, [request.card]: { ...old, owner, box: request.box, at: old?.at ?? now } }, now);
  return { room: joined, invite: invite.standing ? invite : { ...invite, claimed: claimant }, grant };
}

export function readRoom(request: Extract<RoomRequest, { action: "read" }>, stored: Room | undefined, now: number):
  { room: Room; renewed: boolean; unchanged: boolean } {
  const room = held(live(stored, now), request.card, request.owner);
  const renewed = room.expiresAt.getTime() < now + ROOM_LIFETIME_MS - RENEW_AFTER_MS;
  return {
    room: renewed ? { ...room, expiresAt: new Date(now + ROOM_LIFETIME_MS) } : room,
    renewed, unchanged: request.version === room.version,
  };
}

export function writeCard(request: Extract<RoomRequest, { action: "write" }>, stored: Room | undefined, now: number): Room {
  const room = held(live(stored, now), request.card, request.owner);
  const old = room.cards[request.card]!;
  return old.box === request.box ? room : next(room, { ...room.cards, [request.card]: { ...old, box: request.box } }, now);
}

export function leaveRoom(request: Extract<RoomRequest, { action: "leave" }>, stored: Room | undefined, now: number): Room {
  const room = held(live(stored, now), request.card, request.owner);
  const { [request.card]: _, ...cards } = room.cards;
  return next(room, cards, now);
}

/** Removes phones and hands every remaining phone the new key in one step, so nobody keeps an old one unknowingly. */
export function rekeyRoom(request: Extract<RoomRequest, { action: "rekey" }>, stored: Room | undefined, now: number): Room {
  const room = administered(live(stored, now), request.admin);
  // Somebody joined since the owner last looked. The owner reads again and includes them.
  if (request.version !== room.version) throw new Rejected(409);
  const dropped = new Set(request.drop);
  const cards = Object.fromEntries(Object.entries(room.cards).filter(([id]) => !dropped.has(id)).map(([id, card]) => {
    const grant = Object.hasOwn(request.grants, id) ? request.grants[id] : undefined;
    if (!grant) throw new Rejected(409);
    return [id, { ...card, grant }];
  }));
  return { ...next(room, cards, now), epoch: room.epoch + 1 };
}

export { administered, live };
