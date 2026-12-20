import { createHash } from "node:crypto";
import { getApps, initializeApp } from "firebase-admin/app";
import { getFirestore } from "firebase-admin/firestore";
import type { DocumentReference, Firestore } from "firebase-admin/firestore";
import { getMessaging } from "firebase-admin/messaging";
import { getStorage } from "firebase-admin/storage";
import { onDocumentCreated, onDocumentDeleted } from "firebase-functions/v2/firestore";
import { isInvalidTokenCode } from "./peer.js";
import { pushServiceAccount } from "./peerPush.js";

// Run every trigger in the project's own region and least-privilege push identity.
const trigger = { region: "us-central1", serviceAccount: pushServiceAccount } as const;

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

interface SnapshotLike {
  id: string;
  exists: boolean;
  get: (field: string) => unknown;
}

interface LegacyBucket {
  deleteFiles: (options: { prefix: string }) => Promise<unknown>;
  file: (path: string) => { delete: (options: { ignoreNotFound: boolean }) => Promise<unknown> };
}


const INBOX_SYNC_TTL_MS = 86_400_000;
const FIRESTORE_BATCH_LIMIT = 450;

function sha256(value: string | Buffer): string {
  return createHash("sha256").update(value).digest("hex");
}

function stringArray(value: unknown): string[] | null {
  if (!Array.isArray(value) || value.some((entry) => typeof entry !== "string" || entry.length === 0)) return null;
  return [...value] as string[];
}

function unique(values: readonly string[]): boolean {
  return new Set(values).size === values.length;
}

export function resolveGroupParticipantIds(group: SnapshotLike, acceptedMembers: readonly SnapshotLike[]): string[] {
  if (!group.exists) throw new Error("Group is no longer active");
  const ownerUid = group.get("ownerUid");
  if (typeof ownerUid !== "string" || ownerUid.length === 0) throw new Error("Group owner is missing");

  const memberUids = stringArray(group.get("memberUids"));
  const roster = group.get("members");
  if (!memberUids || !unique(memberUids) || !memberUids.includes(ownerUid) || !Array.isArray(roster)) {
    throw new Error("Group member IDs are inconsistent");
  }
  const rosterUids: string[] = [];
  for (const entry of roster) {
    if (typeof entry !== "object" || entry === null) throw new Error("Group roster is malformed");
    const member = entry as Record<string, unknown>;
    const uid = member.uid;
    if (typeof uid !== "string" || uid.length === 0 || (member.isAccepted !== true && member.isOwner !== true)) {
      throw new Error("Group roster contains an unaccepted member");
    }
    if (uid === ownerUid ? member.isOwner !== true : member.isOwner === true) {
      throw new Error("Group roster ownership is inconsistent");
    }
    rosterUids.push(uid);
  }
  if (!unique(rosterUids) || rosterUids.length !== memberUids.length || rosterUids.some((uid) => !memberUids.includes(uid))) {
    throw new Error("Group roster and member IDs differ");
  }
  const userCount = group.get("userCount");
  if (typeof userCount === "number" && userCount !== memberUids.length) throw new Error("Group member count is stale");

  const accepted = new Set<string>([ownerUid]);
  for (const member of acceptedMembers) {
    if (!member.exists || member.id === ownerUid) continue;
    const uid = member.get("uid");
    if (typeof uid === "string" && uid !== member.id) throw new Error("Membership UID is spoofed");
    accepted.add(member.id);
  }
  if (accepted.size !== memberUids.length || [...accepted].some((uid) => !memberUids.includes(uid))) {
    throw new Error("Accepted members and group roster differ");
  }
  return [...accepted];
}

export function validatedNotificationRecipients(params: {
  participants: readonly string[];
  senderUid: unknown;
  requestedUids: readonly string[];
}): string[] {
  if (typeof params.senderUid !== "string" || !params.participants.includes(params.senderUid)) {
    throw new Error("Sender is not a group participant");
  }
  if (!unique(params.requestedUids) || params.requestedUids.some((uid) => !params.participants.includes(uid))) {
    throw new Error("Recipient is not a group participant");
  }
  return params.requestedUids.filter((uid) => uid !== params.senderUid);
}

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
        else if (device && isInvalidTokenCode(entry.error?.code)) stale.push(device);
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
      await Promise.allSettled(stale.map(async (d) => {
        const ref = db.collection("users").doc(d.uid).collection("devices").doc(d.tokenId);
        await db.runTransaction(async (tx) => {
          const current = await tx.get(ref);
          const token = String(current.get("fcmToken") || current.get("token") || current.id);
          if (current.exists && token === d.token) tx.delete(ref);
        });
      }));
    },
  });
}

async function dispatchValidatedGroupRecord(params: {
  groupId: string;
  recordType: PushRecordType;
  recordId: string;
  senderUid: unknown;
  requestedUids: readonly string[];
  useAllParticipants?: boolean;
}) {
  if (params.requestedUids.length === 0 && params.useAllParticipants !== true) return;
  const { db } = adminServices();
  const groupRef = db.collection("groups").doc(params.groupId);
  const [group, members] = await Promise.all([
    groupRef.get(),
    groupRef.collection("members").where("isAccepted", "==", true).get(),
  ]);
  let recipientUids: string[];
  try {
    const participants = resolveGroupParticipantIds(group, members.docs);
    recipientUids = validatedNotificationRecipients({
      participants,
      senderUid: params.senderUid,
      requestedUids: params.requestedUids.length > 0 || params.useAllParticipants !== true ? params.requestedUids : participants,
    });
  } catch {
    return;
  }
  await dispatchFromFirestore(
    params.groupId,
    params.recordType,
    params.recordId,
    recipientUids,
    typeof params.senderUid === "string" ? params.senderUid : undefined,
  );
}

function receiptEnvelopeId(data: Record<string, unknown>): string {
  for (const key of ["envelopeId", "videoReference", "videoEnvelopeId"]) {
    const value = data[key];
    if (typeof value === "string" && value.length > 0) return value;
  }
  return "";
}

function manifestBuffer(value: unknown): Buffer | null {
  if (Buffer.isBuffer(value)) return value;
  if (typeof value === "string") {
    try { return Buffer.from(value, "base64"); } catch { return null; }
  }
  if (typeof value === "object" && value !== null && "toBuffer" in value) {
    const toBuffer = (value as { toBuffer?: unknown }).toBuffer;
    if (typeof toBuffer === "function") {
      const result = toBuffer.call(value) as unknown;
      if (Buffer.isBuffer(result)) return result;
    }
  }
  return null;
}

const MAX_PLIST_DEPTH = 16;

/**
 * Minimal reader for the `bplist00` subset Flashpaper manifests use: dictionaries, arrays, ASCII/UTF-16
 * strings, data, integers and booleans. Returns data objects as Buffers. Throws on anything malformed.
 */
export function parseBinaryPropertyList(bytes: Buffer): unknown {
  if (bytes.length < 40 || bytes.subarray(0, 8).toString("latin1") !== "bplist00") throw new Error("Not a binary plist");
  const trailer = bytes.length - 32;
  const offsetSize = bytes.readUInt8(trailer + 6);
  const refSize = bytes.readUInt8(trailer + 7);
  const objectCount = Number(bytes.readBigUInt64BE(trailer + 8));
  const topObject = Number(bytes.readBigUInt64BE(trailer + 16));
  const tableOffset = Number(bytes.readBigUInt64BE(trailer + 24));
  if (offsetSize < 1 || offsetSize > 8 || refSize < 1 || refSize > 8 || objectCount < 1 || topObject >= objectCount
    || tableOffset < 8 || tableOffset + objectCount * offsetSize > trailer) {
    throw new Error("Invalid binary plist trailer");
  }
  const readUInt = (at: number, size: number): number => {
    if (at < 0 || at + size > trailer) throw new Error("Binary plist read out of bounds");
    let value = 0;
    for (let index = 0; index < size; index += 1) value = value * 256 + bytes.readUInt8(at + index);
    if (!Number.isSafeInteger(value)) throw new Error("Binary plist integer too large");
    return value;
  };
  const objectOffset = (ref: number): number => {
    if (ref >= objectCount) throw new Error("Binary plist reference out of range");
    const offset = readUInt(tableOffset + ref * offsetSize, offsetSize);
    if (offset < 8 || offset >= tableOffset) throw new Error("Binary plist offset out of range");
    return offset;
  };
  const lengthAt = (at: number, info: number): { length: number; start: number } => {
    if (info !== 0xf) return { length: info, start: at + 1 };
    const marker = bytes.readUInt8(at + 1);
    if (marker >> 4 !== 0x1) throw new Error("Invalid binary plist length");
    const size = 1 << (marker & 0xf);
    return { length: readUInt(at + 2, size), start: at + 2 + size };
  };
  const read = (ref: number, depth: number, path: readonly number[]): unknown => {
    if (depth > MAX_PLIST_DEPTH || path.includes(ref)) throw new Error("Binary plist nesting too deep");
    const at = objectOffset(ref);
    const marker = bytes.readUInt8(at);
    const type = marker >> 4;
    const info = marker & 0xf;
    switch (type) {
      case 0x0:
        if (info === 0x8) return false;
        if (info === 0x9) return true;
        if (info === 0x0) return null;
        throw new Error("Unsupported binary plist singleton");
      case 0x1: {
        const size = 1 << info;
        if (size === 8) return Number(bytes.readBigInt64BE(at + 1));
        return readUInt(at + 1, size);
      }
      case 0x4: {
        const { length, start } = lengthAt(at, info);
        if (start + length > tableOffset) throw new Error("Binary plist data out of bounds");
        return Buffer.from(bytes.subarray(start, start + length));
      }
      case 0x5:
      case 0x6: {
        const { length, start } = lengthAt(at, info);
        const byteLength = type === 0x5 ? length : length * 2;
        if (start + byteLength > tableOffset) throw new Error("Binary plist string out of bounds");
        const raw = bytes.subarray(start, start + byteLength);
        return type === 0x5 ? raw.toString("latin1") : Buffer.from(raw).swap16().toString("utf16le");
      }
      case 0xa: {
        const { length, start } = lengthAt(at, info);
        const next = [...path, ref];
        return Array.from({ length }, (_, index) => read(readUInt(start + index * refSize, refSize), depth + 1, next));
      }
      case 0xd: {
        const { length, start } = lengthAt(at, info);
        const next = [...path, ref];
        const result: Record<string, unknown> = Object.create(null) as Record<string, unknown>;
        for (let index = 0; index < length; index += 1) {
          const key = read(readUInt(start + index * refSize, refSize), depth + 1, next);
          if (typeof key !== "string") throw new Error("Binary plist dictionary key is not a string");
          result[key] = read(readUInt(start + (length + index) * refSize, refSize), depth + 1, next);
        }
        return result;
      }
      default:
        throw new Error("Unsupported binary plist object");
    }
  };
  return read(topObject, 0, []);
}

export function expectedReceiptHashes(envelopeId: string, data: Record<string, unknown>): Set<string> | null {
  const manifest = manifestBuffer(data.videoManifest ?? data.videoManifestBase64);
  if (!manifest || envelopeId !== "video-" + sha256(manifest)) return null;

  let manifestHashes: Set<string>;
  try {
    // Apple and current Android write binary property lists; older Android builds wrote JSON.
    const isBinary = manifest.subarray(0, 8).toString("latin1") === "bplist00";
    const parsed = (isBinary ? parseBinaryPropertyList(manifest) : JSON.parse(manifest.toString("utf8"))) as {
      packets?: Record<string, { receiptHash?: unknown } | null>;
    } | null;
    const packets = parsed?.packets;
    if (!packets || typeof packets !== "object" || Array.isArray(packets) || Buffer.isBuffer(packets)) return null;
    const hashes = Object.values(packets).map((packet) => {
      const receiptHash = packet?.receiptHash;
      if (isBinary && Buffer.isBuffer(receiptHash)) return receiptHash.toString("hex");
      if (!isBinary && typeof receiptHash === "string") return Buffer.from(receiptHash, "base64").toString("hex");
      throw new Error("Missing receipt hash");
    });
    if (hashes.length === 0 || !unique(hashes) || hashes.some((hash) => !/^[0-9a-f]{64}$/.test(hash))) return null;
    manifestHashes = new Set(hashes);
  } catch {
    return null;
  }

  const raw = data.expectedReceiptHashes;
  if (raw === undefined) return manifestHashes;
  if (!Array.isArray(raw)) return null;
  const hashes = stringArray(raw)?.map((value) => value.toLowerCase());
  if (!hashes || !unique(hashes) || hashes.some((hash) => !/^[0-9a-f]{64}$/.test(hash))) return null;
  if (hashes.length !== manifestHashes.size || hashes.some((hash) => !manifestHashes.has(hash))) return null;
  return manifestHashes;
}

export function ownedLegacyVideoPath(groupId: string, envelopeId: string, pointer: unknown): string | null | undefined {
  const direct = `groups/${groupId}/videoEnvelopes/${envelopeId}.bin`;
  if (pointer === undefined || pointer === null) return direct;
  if (typeof pointer !== "string" || pointer.length === 0) return undefined;
  if (pointer.startsWith("drive:")) return null;
  if (pointer === direct || pointer.startsWith(`groups/${groupId}/video-envelopes/${envelopeId}/`)) return pointer;
  return undefined;
}

export function parentFirstCleanupBatches<T>(parent: T, receipts: readonly T[], limit = FIRESTORE_BATCH_LIMIT): T[][] {
  if (limit < 2) throw new Error("A cleanup batch must fit the parent and a receipt");
  const batches: T[][] = [];
  const refs = [parent, ...receipts];
  for (let index = 0; index < refs.length; index += limit) batches.push(refs.slice(index, index + limit));
  return batches;
}

async function matchingVideoReceipts(groupRef: DocumentReference, envelopeId: string) {
  const collection = groupRef.collection("videoReceipts");
  const nested = groupRef.collection("videoEnvelopes").doc(envelopeId).collection("receipts");
  const [byEnvelopeId, byVideoReference, nestedReceipts] = await Promise.all([
    collection.where("envelopeId", "==", envelopeId).get(),
    collection.where("videoReference", "==", envelopeId).get(),
    nested.get(),
  ]);
  const receipts = new Map<string, DocumentReference>();
  for (const doc of [...byEnvelopeId.docs, ...byVideoReference.docs, ...nestedReceipts.docs]) {
    if (receiptEnvelopeId(doc.data()) === envelopeId) receipts.set(doc.ref.path, doc.ref);
  }
  return [...receipts.values()];
}

export async function cleanupCompletedVideoEnvelope(params: {
  db: Firestore;
  groupId: string;
  envelopeId: string;
  bucket?: LegacyBucket;
}) {
  const groupRef = params.db.collection("groups").doc(params.groupId);
  const envelopeRef = groupRef.collection("videoEnvelopes").doc(params.envelopeId);
  const envelope = await envelopeRef.get();
  const receipts = await matchingVideoReceipts(groupRef, params.envelopeId);

  if (!envelope.exists) {
    for (let index = 0; index < receipts.length; index += FIRESTORE_BATCH_LIMIT) {
      const batch = params.db.batch();
      for (const ref of receipts.slice(index, index + FIRESTORE_BATCH_LIMIT)) batch.delete(ref);
      await batch.commit();
    }
    return { status: "missingParent" as const, deletedReceipts: receipts.length };
  }

  const data = envelope.data() ?? {};
  const expected = expectedReceiptHashes(params.envelopeId, data);
  if (!expected) return { status: "pending" as const, deletedReceipts: 0 };
  const delivered = new Set(receipts.map((ref) => sha256(ref.id)));
  if (![...expected].every((hash) => delivered.has(hash))) return { status: "pending" as const, deletedReceipts: 0 };

  const pointer = data.ciphertextStoragePath ?? data.ciphertextPath;
  const path = ownedLegacyVideoPath(params.groupId, params.envelopeId, pointer);
  if (path === undefined) return { status: "pending" as const, deletedReceipts: 0 };
  if (params.bucket && path !== null) await params.bucket.file(path).delete({ ignoreNotFound: true });

  const batches = parentFirstCleanupBatches(envelopeRef, receipts);
  for (const refs of batches) {
    const batch = params.db.batch();
    for (const ref of refs) batch.delete(ref);
    await batch.commit();
  }
  return { status: "deleted" as const, deletedReceipts: receipts.length };
}

function legacyPublicMessagePath(messageId: string, pointer: unknown): string | null {
  if (typeof pointer === "string" && pointer.startsWith("drive:")) return null;
  const fallback = `groups/public/messages/${messageId}/ciphertext.dat`;
  if (pointer === undefined || pointer === null) return fallback;
  if (typeof pointer !== "string" || !pointer.startsWith(`groups/public/messages/${messageId}/`)) return null;
  return pointer;
}

export async function cleanupDeletedGroup(params: { db: Firestore; groupRef: DocumentReference; groupId: string; bucket?: LegacyBucket }) {
  if (params.bucket) await params.bucket.deleteFiles({ prefix: `groups/${params.groupId}/` });
  const [invites, publicMessages] = await Promise.all([
    params.db.collection("invites").where("groupId", "==", params.groupId).get(),
    params.db.collection("publicMessages").where("groupId", "==", params.groupId).get(),
  ]);
  if (params.bucket) {
    for (const message of publicMessages.docs) {
      const data = message.data();
      const path = legacyPublicMessagePath(message.id, data.ciphertextStoragePath ?? data.ciphertextPath);
      if (path) await params.bucket.file(path).delete({ ignoreNotFound: true });
    }
  }
  const refs = [...invites.docs.map((doc) => doc.ref), ...publicMessages.docs.map((doc) => doc.ref)];
  for (let index = 0; index < refs.length; index += FIRESTORE_BATCH_LIMIT) {
    const batch = params.db.batch();
    for (const ref of refs.slice(index, index + FIRESTORE_BATCH_LIMIT)) batch.delete(ref);
    await batch.commit();
  }
  await params.db.recursiveDelete(params.groupRef);
}

export const onMessageCreated = onDocumentCreated({ ...trigger, document: "groups/{groupId}/messages/{messageId}" }, async (event) => {
  const data = event.data?.data();
  if (!data || (typeof data.groupId === "string" && data.groupId !== event.params.groupId)) return;
  const recipient = data.recipientUid ?? data.recipientRecordName;
  await dispatchValidatedGroupRecord({
    groupId: event.params.groupId,
    recordType: "Message",
    recordId: event.params.messageId,
    senderUid: data.creatorUid,
    requestedUids: typeof recipient === "string" && recipient ? [recipient] : [],
  });
});

export const onPublicMessageCreated = onDocumentCreated({ ...trigger, document: "publicMessages/{messageId}" }, async (event) => {
  const data = event.data?.data();
  if (!data || typeof data.groupId !== "string" || !data.groupId) return;
  const recipient = data.recipientUid ?? data.recipientRecordName;
  await dispatchValidatedGroupRecord({
    groupId: data.groupId,
    recordType: "Message",
    recordId: event.params.messageId,
    senderUid: data.creatorUid,
    requestedUids: typeof recipient === "string" && recipient ? [recipient] : [],
  });
});

export const onVideoEnvelopeCreated = onDocumentCreated({ ...trigger, document: "groups/{groupId}/videoEnvelopes/{envelopeId}" }, async (event) => {
  const data = event.data?.data();
  if (!data || data.groupId !== event.params.groupId) return;
  const requested = data.recipientUids === undefined ? [] : stringArray(data.recipientUids);
  if (!requested) return;
  await dispatchValidatedGroupRecord({
    groupId: event.params.groupId,
    recordType: "VideoEnvelope",
    recordId: event.params.envelopeId,
    senderUid: data.creatorUid,
    requestedUids: requested,
    useAllParticipants: true,
  });
});

export const onVideoReceiptCreated = onDocumentCreated({ ...trigger, document: "groups/{groupId}/videoReceipts/{receiptId}", retry: true }, async (event) => {
  const data = event.data?.data();
  if (!data) return;
  const envelopeId = receiptEnvelopeId(data);
  if (!envelopeId || data.groupId !== event.params.groupId) return;
  const { db } = adminServices();
  await cleanupCompletedVideoEnvelope({
    db,
    groupId: event.params.groupId,
    envelopeId,
    bucket: getStorage().bucket(),
  });
});

export const onNestedVideoReceiptCreated = onDocumentCreated({ ...trigger, document: "groups/{groupId}/videoEnvelopes/{envelopeId}/receipts/{receiptId}", retry: true }, async (event) => {
  const data = event.data?.data();
  if (!data) return;
  const envelopeId = receiptEnvelopeId(data);
  if (!envelopeId || envelopeId !== event.params.envelopeId || data.groupId !== event.params.groupId) return;
  const { db } = adminServices();
  await cleanupCompletedVideoEnvelope({
    db,
    groupId: event.params.groupId,
    envelopeId,
    bucket: getStorage().bucket(),
  });
});

export const onGroupDeleted = onDocumentDeleted({ ...trigger, document: "groups/{groupId}", retry: true }, async (event) => {
  const groupRef = event.data?.ref;
  if (!groupRef) return;
  const { db } = adminServices();
  await cleanupDeletedGroup({
    db,
    groupRef,
    groupId: event.params.groupId,
    bucket: getStorage().bucket(),
  });
});

export { peerPush } from "./peerPush.js";
