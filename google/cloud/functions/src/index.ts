import { getApps, initializeApp } from "firebase-admin/app";
import { getFirestore } from "firebase-admin/firestore";
import { getMessaging } from "firebase-admin/messaging";
import { onDocumentCreated } from "firebase-functions/v2/firestore";

export type PushRecordType = "Message" | "VideoEnvelope";
export interface DeviceTokenRef { uid: string; tokenId: string; token: string }
export interface SilentMulticastMessage {
  tokens: string[];
  data: { type: "inbox_sync"; groupId: string; recordType: PushRecordType; recordId: string };
  android: { priority: "high" };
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

export async function dispatchSilentPushForRecord(params: DispatchSilentPushParams) {
  const targetUids = [...new Set(params.recipientUids.filter((u) => u && u !== params.senderUid))];
  if (targetUids.length === 0) return { targetedUsers: 0, attemptedTokens: 0, deliveredCount: 0, prunedCount: 0 };

  const devices = (await params.loadDeviceTokens(targetUids)).filter((d) => d.token.length > 0);
  if (devices.length === 0) return { targetedUsers: targetUids.length, attemptedTokens: 0, deliveredCount: 0, prunedCount: 0 };

  let deliveredCount = 0;
  const stale: DeviceTokenRef[] = [];
  for (let i = 0; i < devices.length; i += 500) {
    const chunk = devices.slice(i, i + 500);
    const res = await params.sendMulticast({
      tokens: chunk.map((d) => d.token),
      data: { type: "inbox_sync", groupId: params.groupId, recordType: params.recordType, recordId: params.recordId },
      android: { priority: "high" },
    });
    res.responses.forEach((entry, idx) => {
      const device = chunk[idx];
      if (entry.success) deliveredCount += 1;
      else if (device && entry.error?.code && INVALID_TOKEN_CODES.has(entry.error.code)) stale.push(device);
    });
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

export const onVideoEnvelopeCreated = onDocumentCreated("groups/{groupId}/videoEnvelopes/{envelopeId}", async (event) => {
  const data = event.data?.data();
  if (!data) return;
  const groupRef = adminServices().db.collection("groups").doc(event.params.groupId);
  let recipientUids = Array.isArray(data.recipientUids) ? data.recipientUids.filter((u): u is string => typeof u === "string") : [];
  if (recipientUids.length === 0) {
    recipientUids = (await groupRef.collection("members").where("isAccepted", "==", true).get()).docs.map((d) => d.id);
    if (recipientUids.length === 0) {
      const memberUids = (await groupRef.get()).get("memberUids");
      if (Array.isArray(memberUids)) recipientUids = memberUids.filter((u): u is string => typeof u === "string");
    }
  }
  const senderUid = typeof data.creatorUid === "string" ? data.creatorUid : undefined;
  await dispatchFromFirestore(event.params.groupId, "VideoEnvelope", event.params.envelopeId, recipientUids, senderUid);
});

export { peerPush } from "./peerPush.js";
