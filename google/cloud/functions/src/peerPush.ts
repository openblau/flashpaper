import { randomBytes } from "node:crypto";
import { onRequest } from "firebase-functions/v2/https";
import { defineString, expr, projectID } from "firebase-functions/params";
import { getApps, initializeApp } from "firebase-admin/app";
import { getAppCheck } from "firebase-admin/app-check";
import { getAuth } from "firebase-admin/auth";
import { getFirestore } from "firebase-admin/firestore";
import { getMessaging } from "firebase-admin/messaging";
import {
  digest, isInvalidTokenCode, parseBody, parseRedeem, parseStream, peerMessage, redeemTicket,
  Rejected, STREAM_TICKET_TTL_MS, streamSession, transition,
} from "./peer.js";
import type { Route, StreamTicket } from "./peer.js";

const environment = defineString("FLASHPAPER_ENVIRONMENT", { default: "prod" });
// Terraform's least-privilege runtime identity, shared by peerPush and the Firestore triggers.
export const pushServiceAccount = expr`flashpaper-${environment}-push@${projectID}.iam.gserviceaccount.com`;
const configuredAppCheckIds = defineString("ALLOWED_APP_CHECK_IDS", { default: "" });
const defaultAppCheckIds = [
  "1:31889313846:ios:fe0d6ded759890f4270897",
  "1:31889313846:android:bff46ab61c652cf5270897",
];

export function isAllowedAppCheckId(appId: string): boolean {
  try {
    const configured = configuredAppCheckIds.value();
    const allowed: unknown = configured ? JSON.parse(configured) : defaultAppCheckIds;
    return Array.isArray(allowed) && allowed.every(id => typeof id === "string") && allowed.includes(appId);
  } catch {
    return false;
  }
}

async function authenticate(appCheck: string | undefined, authorization: string | undefined) {
  try {
    if (appCheck && !authorization) {
      const verified = await getAppCheck().verifyToken(appCheck);
      if (isAllowedAppCheckId(verified.appId)) return "app:" + digest(appCheck);
    } else if (authorization?.startsWith("Bearer ") && !appCheck) {
      const decoded = await getAuth().verifyIdToken(authorization.slice(7));
      if (decoded.firebase.sign_in_provider === "google.com") return "android:" + decoded.uid;
    }
  } catch {
    // Never expose the supplied credential or a provider's diagnostic in a response.
  }
  throw new Rejected(401);
}

export const peerPush = onRequest({
  region: "us-central1", invoker: "public", maxInstances: 4, timeoutSeconds: 20, memory: "256MiB",
  serviceAccount: pushServiceAccount, cpu: 1, concurrency: 12,
}, async (req, res) => {
  res.set("Cache-Control", "no-store");
  try {
    if (req.method !== "POST") throw new Rejected(405);
    if (!req.is("application/json") || req.rawBody.length > 1024) throw new Rejected(400);
    if (!getApps().length) initializeApp();
    const db = getFirestore();
    const now = Date.now();
    // Single-use stream ticket redemption called by the WebSocket relay with zero user/app credentials.
    if (req.body?.action === "redeem") {
      const ticket = parseRedeem(req.body);
      const ref = db.collection("streamTickets").doc(digest(ticket));
      const session = await db.runTransaction(async tx => {
        const snap = await tx.get(ref);
        const data = snap.data();
        if (!data) throw new Rejected(403);
        const record: StreamTicket = {
          room: String(data.room ?? ""),
          side: data.side,
          expiresAt: data.expiresAt.toDate(),
          routeId: data.routeId === undefined ? undefined : String(data.routeId),
          peerId: data.peerId === undefined ? undefined : String(data.peerId),
          ownerHash: data.ownerHash === undefined ? undefined : String(data.ownerHash),
        };
        let incoming: Route | undefined;
        let outgoing: Route | undefined;
        if (record.routeId && record.peerId) {
          const routes = db.collection("pushRoutes");
          const docs = await Promise.all([tx.get(routes.doc(record.routeId)), tx.get(routes.doc(record.peerId))]);
          [incoming, outgoing] = docs.map(doc => {
            const route = doc.data();
            return route ? { ...route, expiresAt: route.expiresAt.toDate() } as Route : undefined;
          });
        }
        tx.delete(ref);
        return redeemTicket(record, now, incoming, outgoing);
      });
      res.status(200).json(session);
      return;
    }
    const body = req.body?.action === "stream" ? parseStream(req.body) : parseBody(req.body);
    const caller = await authenticate(req.get("X-Firebase-AppCheck"), req.get("Authorization"));
    // No message documents. Caller and stable owner counters are separate from private tokens.
    // Route management (register/revoke/stream) is charged to the route *and* its owner credential,
    // so it survives an App Check token refresh but never shares a bucket with senders: anyone who
    // knows a destination route (every paired peer) cannot exhaust its owner's management calls.
    // Sends are charged per caller here and per destination by transition()'s route send limit.
    const bucket = db.collection("pushLimits").doc(digest(caller));
    const ownerBucket = "owner" in body
      ? db.collection("pushRouteLimits").doc(digest("owner/v1\n" + body.route + "\n" + body.owner))
      : undefined;
    const minute = Math.floor(now / 60000);
    await db.runTransaction(async tx => {
      const [limit, ownerLimit] = await Promise.all([tx.get(bucket), ownerBucket ? tx.get(ownerBucket) : undefined]);
      const limitData = limit.data();
      const ownerLimitData = ownerLimit?.data();
      const count = limitData?.minute === minute ? limitData.count + 1 : 1;
      const ownerCount = ownerLimitData?.minute === minute ? ownerLimitData.count + 1 : 1;
      if (count > 90 || ownerCount > 90) throw new Rejected(429);
      const expiresAt = new Date(now + 3600_000);
      tx.set(bucket, { minute, count, expiresAt });
      if (ownerBucket) tx.set(ownerBucket, { minute, count: ownerCount, expiresAt });
    });
    if (body.action === "stream") {
      const routes = db.collection("pushRoutes");
      const docs = await db.getAll(routes.doc(digest(body.route)), routes.doc(digest(body.peer)));
      const [incoming, outgoing] = docs.map(doc => {
        const data = doc.data();
        return data ? { ...data, expiresAt: data.expiresAt.toDate() } as Route : undefined;
      });
      const session = streamSession(body, incoming, outgoing, now);
      const ticket = randomBytes(32).toString("base64url");
      await db.collection("streamTickets").doc(digest(ticket)).set({
        room: session.room,
        side: session.side,
        routeId: digest(body.route),
        peerId: digest(body.peer),
        ownerHash: digest(body.owner),
        expiresAt: new Date(now + STREAM_TICKET_TTL_MS),
      });
      res.status(200).json({ ticket });
      return;
    }
    const ref = db.collection("pushRoutes").doc(digest(body.route));
    if (body.action === "register") {
      // Reject arbitrary strings before allocating a long-lived routing record.
      await getMessaging().send({ token: body.token, data: { type: "peer_check" } }, true);
    }
    const route = await db.runTransaction(async tx => {
      const old = (await tx.get(ref)).data();
      const current = old ? { ...old, expiresAt: old.expiresAt.toDate() } as Route : undefined;
      const next = transition(body, current, now);
      if (next) tx.set(ref, { ...next });
      else if (current) tx.delete(ref);
      return next;
    });
    if ("box" in body && route) {
      try {
        await getMessaging().send(peerMessage(body, route.token, now));
      } catch (error) {
        if (isInvalidTokenCode((error as { code?: string }).code)) {
          await db.runTransaction(async tx => {
            const current = (await tx.get(ref)).data();
            if (current?.token === route.token) tx.delete(ref);
          });
          throw new Rejected(404);
        }
        throw error;
      }
    }
    res.status(204).end();
  } catch (error) {
    if (error instanceof Rejected) {
      res.status(error.status).end();
      return;
    }
    const code = (error as { code?: unknown })?.code;
    // Logs must never include a route, bearer token, encrypted packet or FCM registration.
    console.error("Peer push failed", typeof code === "string" && /^messaging\/[a-z-]+$/.test(code) ? code : "server");
    res.status(code === "messaging/third-party-auth-error" ? 502 : 503).end();
  }
});
