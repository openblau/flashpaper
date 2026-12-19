import { getApps, initializeApp } from "firebase-admin/app";
import { getFirestore } from "firebase-admin/firestore";
import { getMessaging } from "firebase-admin/messaging";
import { onDocumentCreated } from "firebase-functions/v2/firestore";

export type PushRecordType = "Message" | "VideoEnvelope";
export interface DeviceTokenRef { uid: string; tokenId: string; token: string }
export interface SilentMulticastMessage {
  tokens: string[];
  data: { type: "inbox_sync"; groupId: string; recordType: PushRecordType; recordId: string; recipientUid: string };
  android: { priority: "high"; collapseKey: "inbox_sync"; ttl: number };
}
export interface MulticastSendResult {
  responses: ReadonlyArray<{ success: boolean; error?: { code?: string } }>;
}
export interface DispatchSilentPushParams {
  groupId: string;
  recordType: PushRecordType;
  recordId: string;
  recipientUids: readonly string[];
  senderUid?: string;
  loadDeviceTokens: (uids: string[]) => Promise<DeviceTokenRef[]>;
  sendMulticast: (message: SilentMulticastMessage) => Promise<MulticastSendResult>;
  pruneTokens: (stale: DeviceTokenRef[]) => Promise<void>;
}

const INVALID_TOKEN_CODES = new Set([
  "UNREGISTERED",
  "INVALID_ARGUMENT",
  "messaging/registration-token-not-registered",
  "messaging/invalid-registration-token",
]);

const INBOX_SYNC_TTL_MS = 86_400_000;

export async function dispatchSilentPushForRecord(params: DispatchSilentPushParams) {
  const targetUids = [...new Set(params.recipientUids.filter((u) => u && u !== params.senderUid))];
  if (targetUids.length === 0) return { targetedUsers: 0, attemptedTokens: 0, deliveredCount: 0, prunedCount: 0 };

  const devices = (await params.loadDeviceTokens(targetUids))
    .filter((d) => d.token.length > 0 && targetUids.includes(d.uid));
  if (devices.length === 0) return { targetedUsers: targetUids.length, attemptedTokens: 0, deliveredCount: 0, prunedCount: 0 };

  const devicesByAccount = new Map<string, DeviceTokenRef[]>();
  for (const device of devices) {
    const accountDevices = devicesByAccount.get(device.uid) ?? [];
    accountDevices.push(device);
    devicesByAccount.set(device.uid, accountDevices);
  }

  let deliveredCount = 0;
  const stale: DeviceTokenRef[] = [];
  for (const [recipientUid, accountDevices] of devicesByAccount) {
    for (let i = 0; i < accountDevices.length; i += 500) {
      const chunk = accountDevices.slice(i, i + 500);
      const res = await params.sendMulticast({
        tokens: chunk.map((d) => d.token),
        data: {
          type: "inbox_sync", groupId: params.groupId, recordType: params.recordType,
          recordId: params.recordId, recipientUid,
        },
        android: { priority: "high", collapseKey: "inbox_sync", ttl: INBOX_SYNC_TTL_MS },
      });
      res.responses.forEach((entry, idx) => {
        const device = chunk[idx];
        if (entry.success) deliveredCount += 1;
        else if (device && entry.error?.code && INVALID_TOKEN_CODES.has(entry.error.code)) stale.push(device);
      });
    }
  }
  if (stale.length > 0) await params.pruneTokens(stale);
  return { targetedUsers: targetUids.length, attemptedTokens: devices.length, deliveredCount, prunedCount: stale.length };
}

function adminServices() {
  if (getApps().length === 0) initializeApp();
  return { db: getFirestore(), messaging: getMessaging() };
}

async function dispatchFromFirestore(groupId: string, recordType: PushRecordType, recordId: string, recipientUids: string[], senderUid?: string) {
  const { db, messaging } = adminServices();
  await dispatchSilentPushForRecord({
    groupId, recordType, recordId, recipientUids, senderUid,
    loadDeviceTokens: async (uids) => {
      const snaps = await Promise.all(uids.map((uid) => db.collection("users").doc(uid).collection("devices").get()));
      return snaps.flatMap((snap, i) => snap.docs.map((doc) => ({
        uid: uids[i] ?? "",
        tokenId: doc.id,
        token: String(doc.get("fcmToken") || doc.get("token") || doc.id),
      })));
    },
    sendMulticast: (message) => messaging.sendEachForMulticast(message),
    pruneTokens: async (stale) => {
      await Promise.allSettled(stale.map((d) => db.collection("users").doc(d.uid).collection("devices").doc(d.tokenId).delete()));
    },
  });
}

export const onMessageCreated = onDocumentCreated("groups/{groupId}/messages/{messageId}", async (event) => {
  const data = event.data?.data();
  if (!data) return;
  const recipient = data.recipientUid ?? data.recipientRecordName;
  const recipientUids = typeof recipient === "string" && recipient ? [recipient] : [];
  const senderUid = typeof data.creatorUid === "string" ? data.creatorUid : undefined;
  await dispatchFromFirestore(event.params.groupId, "Message", event.params.messageId, recipientUids, senderUid);
});

export const onPublicMessageCreated = onDocumentCreated("publicMessages/{messageId}", async (event) => {
  const data = event.data?.data();
  if (!data) return;
  const recipient = data.recipientUid ?? data.recipientRecordName;
  const recipientUids = typeof recipient === "string" && recipient ? [recipient] : [];
  const groupId = typeof data.groupId === "string" && data.groupId ? data.groupId : "public";
  const senderUid = typeof data.creatorUid === "string" ? data.creatorUid : undefined;
  await dispatchFromFirestore(groupId, "Message", event.params.messageId, recipientUids, senderUid);
});

export const onVideoEnvelopeCreated = onDocumentCreated("groups/{groupId}/videoEnvelopes/{envelopeId}", async (event) => {
  const data = event.data?.data();
  if (!data) return;
  const groupRef = adminServices().db.collection("groups").doc(event.params.groupId);
  let recipientUids = Array.isArray(data.recipientUids) ? data.recipientUids.filter((u): u is string => typeof u === "string") : [];
  if (recipientUids.length === 0) {
    // Group owners are stored on the group document (`ownerUid`), not inside the `/members` subcollection.
    // Fetch both in parallel so members' videos always notify the group owner too.
    const [membersSnap, groupSnap] = await Promise.all([
      groupRef.collection("members").where("isAccepted", "==", true).get(),
      groupRef.get(),
    ]);
    const acceptedMemberIds = membersSnap.docs.map((d) => d.id);
    const ownerUid = groupSnap.get("ownerUid");
    const resolved = new Set<string>(acceptedMemberIds);
    if (typeof ownerUid === "string" && ownerUid.length > 0) {
      resolved.add(ownerUid);
    }
    if (acceptedMemberIds.length === 0) {
      const memberUids = groupSnap.get("memberUids");
      if (Array.isArray(memberUids)) {
        for (const uid of memberUids) {
          if (typeof uid === "string" && uid.length > 0) resolved.add(uid);
        }
      }
    }
    recipientUids = [...resolved];
  }
  const senderUid = typeof data.creatorUid === "string" ? data.creatorUid : undefined;
  await dispatchFromFirestore(event.params.groupId, "VideoEnvelope", event.params.envelopeId, recipientUids, senderUid);
});

export { peerPush } from "./peerPush.js";
