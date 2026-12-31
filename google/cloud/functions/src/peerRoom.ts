import { onRequest } from "firebase-functions/v2/https";
import { getApps, initializeApp } from "firebase-admin/app";
import { getFirestore } from "firebase-admin/firestore";
import type { DocumentData } from "firebase-admin/firestore";
import { digest, Rejected } from "./peer.js";
import { authenticate, pushServiceAccount } from "./peerPush.js";
import {
  administered, joinRoom, leaveRoom, live, makeInvite, openRoom, parseRoomRequest, readRoom, rekeyRoom, reply, writeCard,
} from "./room.js";
import type { Invite, Room, RoomReply } from "./room.js";

export const MAX_ROOM_REQUESTS_PER_MINUTE = 90;

function record<T extends { expiresAt: Date }>(data: DocumentData | undefined): T | undefined {
  return data ? { ...data, expiresAt: data.expiresAt.toDate() } as T : undefined;
}

export const peerRoom = onRequest({
  region: "us-central1", invoker: "public", maxInstances: 4, timeoutSeconds: 20, memory: "256MiB",
  serviceAccount: pushServiceAccount, cpu: 1, concurrency: 12,
}, async (req, res) => {
  res.set("Cache-Control", "no-store");
  try {
    if (req.method !== "POST") throw new Rejected(405);
    // Only a key change for a full group comes near this size: one sealed key for each phone.
    if (!req.is("application/json") || req.rawBody.length > 96 * 1024) throw new Rejected(400);
    if (!getApps().length) initializeApp();
    const db = getFirestore();
    const now = Date.now();
    const body = parseRoomRequest(req.body);
    const caller = await authenticate(req.get("X-Firebase-AppCheck"), req.get("Authorization"));
    // Room requests have their own budget, so looking up a group never uses up the budget for sending taps.
    const bucket = db.collection("pushLimits").doc(digest("room/v1\n" + caller));
    const minute = Math.floor(now / 60_000);
    await db.runTransaction(async tx => {
      const limit = (await tx.get(bucket)).data();
      const count = limit?.minute === minute ? limit.count + 1 : 1;
      if (count > MAX_ROOM_REQUESTS_PER_MINUTE) throw new Rejected(429);
      tx.set(bucket, { minute, count, expiresAt: new Date(now + 3600_000) });
    });

    const rooms = db.collection("peerRooms");
    const invites = db.collection("peerRoomInvites");
    const result = await db.runTransaction(async (tx): Promise<RoomReply | null> => {
      if (body.action === "join") {
        const inviteRef = invites.doc(digest(body.invite));
        const invite = record<Invite>((await tx.get(inviteRef)).data());
        const roomRef = invite && rooms.doc(invite.room);
        const room = roomRef && record<Room>((await tx.get(roomRef)).data());
        const joined = joinRoom(body, invite, room, now);
        if (joined.room !== room) tx.set(roomRef!, { ...joined.room });
        if (joined.invite !== invite) tx.set(inviteRef, { ...joined.invite });
        // Older apps redeem the same link through its push route. One link admits one phone, whichever way it is used.
        if (joined.invite.route) tx.delete(db.collection("pushRoutes").doc(joined.invite.route));
        return reply(joined.room, body.card, joined.grant);
      }
      const ref = rooms.doc(digest(body.room));
      const room = record<Room>((await tx.get(ref)).data());
      const save = (next: Room) => { if (next !== room) tx.set(ref, { ...next }); return next; };
      switch (body.action) {
        case "open": return reply(save(openRoom(body, room, now)), body.card);
        case "read": {
          const read = readRoom(body, room, now);
          if (read.renewed) tx.set(ref, { ...read.room });
          return read.unchanged ? null : reply(read.room, body.card);
        }
        case "write": return reply(save(writeCard(body, room, now)), body.card);
        case "leave": save(leaveRoom(body, room, now)); return null;
        case "rekey": return reply(save(rekeyRoom(body, room, now)), "");
        case "invite": {
          const inviteRef = invites.doc(digest(body.invite));
          const old = record<Invite>((await tx.get(inviteRef)).data());
          tx.set(inviteRef, { ...makeInvite(body, room, old, now) });
          return null;
        }
        case "revoke": {
          administered(live(room, now), body.admin);
          const inviteRef = invites.doc(digest(body.invite));
          const old = record<Invite>((await tx.get(inviteRef)).data());
          if (old && old.room !== ref.id) throw new Rejected(403);
          if (old) tx.delete(inviteRef);
          return null;
        }
        case "close": {
          if (!room) return null;
          administered(room, body.admin);
          tx.delete(ref);
          return null;
        }
      }
    });
    if (result) res.status(200).json(result);
    else res.status(204).end();
  } catch (error) {
    if (error instanceof Rejected) {
      res.status(error.status).end();
      return;
    }
    // Logs must never include a room, card, invitation or credential.
    console.error("Peer room failed", "server");
    res.status(503).end();
  }
});
