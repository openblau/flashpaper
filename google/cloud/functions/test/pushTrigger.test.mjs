import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { register } from "node:module";
import { describe, it } from "node:test";

// Mock the trigger entry point's direct imports only. The Functions SDK also
// imports firebase-admin/app internally and needs its complete ESM exports.
const virtualFirebaseLoader = `
export async function resolve(specifier, context, nextResolve) {
  if (context.parentURL !== ${JSON.stringify(new URL("../dist/index.js", import.meta.url).href)}) {
    return nextResolve(specifier, context);
  }
  if (specifier === "firebase-functions/v2/firestore" || ["firebase-admin/app", "firebase-admin/firestore", "firebase-admin/messaging", "firebase-admin/storage"].includes(specifier)) {
    return { shortCircuit: true, url: "virtual:" + specifier };
  }
  return nextResolve(specifier, context);
}
export async function load(url, context, nextLoad) {
  if (url === "virtual:firebase-functions/v2/firestore") {
    return {
      shortCircuit: true,
      format: "module",
      source: "const options = (value) => typeof value === 'string' ? value : value.document; export const onDocumentCreated = (document, run) => ({ document: options(document), run }); export const onDocumentUpdated = (document, run) => ({ document: options(document), run }); export const onDocumentDeleted = (document, run) => ({ document: options(document), run });",
    };
  }
  if (url === "virtual:firebase-admin/app") {
    return {
      shortCircuit: true,
      format: "module",
      source: "export const getApps = () => globalThis.__fpAdminMock?.apps ?? [{}]; export const initializeApp = () => {};",
    };
  }
  if (url === "virtual:firebase-admin/firestore") {
    return {
      shortCircuit: true,
      format: "module",
      source: "export const getFirestore = () => globalThis.__fpAdminMock.db; export const FieldValue = { delete: () => ({ __op: 'DELETE' }) };",
    };
  }
  if (url === "virtual:firebase-admin/messaging") {
    return {
      shortCircuit: true,
      format: "module",
      source: "export const getMessaging = () => globalThis.__fpAdminMock.messaging;",
    };
  }
  if (url === "virtual:firebase-admin/storage") {
    return {
      shortCircuit: true,
      format: "module",
      source: "export const getStorage = () => globalThis.__fpAdminMock.storage;",
    };
  }
  return nextLoad(url, context);
}
`;

register(`data:text/javascript,${encodeURIComponent(virtualFirebaseLoader)}`);

const {
  cleanupCompletedVideoEnvelope,
  cleanupDeletedGroup,
  cleanupVideoEnvelopesForActiveParticipants,
  dispatchSilentPushForRecord,
  expectedReceiptHashes,
  onGroupDeleted,
  onGroupUpdated,
  onMessageCreated,
  onNestedVideoReceiptCreated,
  onPublicMessageCreated,
  onVideoEnvelopeCreated,
  onVideoReceiptCreated,
  ownedLegacyVideoPath,
  parentFirstCleanupBatches,
  parseBinaryPropertyList,
  resolveGroupParticipantIds,
  validatedNotificationRecipients,
} = await import("../dist/index.js");

describe("Firestore-to-FCM silent push trigger", () => {
  it("sends strictly data-only high-priority silent push on Message creation", async () => {
    const sentMessages = [];
    const pruned = [];

    const result = await dispatchSilentPushForRecord({
      groupId: "group-1",
      recordType: "Message",
      recordId: "MSG-UUID-123",
      recipientUids: ["alice"],
      senderUid: "bob",
      loadDeviceTokens: async (uids) => {
        assert.deepEqual(uids, ["alice"]);
        return [{ uid: "alice", tokenId: "dev-a1", token: "fcm-token-alice-1" }];
      },
      sendMulticast: async (message) => {
        sentMessages.push(message);
        return { responses: [{ success: true }] };
      },
      pruneTokens: async (stale) => {
        pruned.push(...stale);
      },
    });

    assert.deepEqual(result, {
      targetedUsers: 1,
      attemptedTokens: 1,
      deliveredCount: 1,
      prunedCount: 0,
    });
    assert.equal(sentMessages.length, 1);
    assert.deepEqual(sentMessages[0], {
      tokens: ["fcm-token-alice-1"],
      data: {
        type: "inbox_sync",
        groupId: "group-1",
        recordType: "Message",
        recordId: "MSG-UUID-123",
        recipientUid: "alice",
      },
      android: { priority: "high", collapseKey: "inbox_sync", ttl: 86_400_000 },
    });
    assert.equal("notification" in sentMessages[0], false);
    assert.equal(pruned.length, 0);
  });

  it("fans out VideoEnvelope silent push to all group recipients excluding senderUid", async () => {
    const loadedUids = [];
    const sentMessages = [];

    const result = await dispatchSilentPushForRecord({
      groupId: "group-crew",
      recordType: "VideoEnvelope",
      recordId: "video-" + "a".repeat(64),
      recipientUids: ["sender-1", "alice", "charlie", "alice", ""],
      senderUid: "sender-1",
      loadDeviceTokens: async (uids) => {
        loadedUids.push(...uids);
        return [
          { uid: "alice", tokenId: "a-phone", token: "tok-a1" },
          { uid: "alice", tokenId: "a-tablet", token: "tok-a2" },
          { uid: "charlie", tokenId: "c-phone", token: "tok-c1" },
        ];
      },
      sendMulticast: async (message) => {
        sentMessages.push(message);
        return { responses: message.tokens.map(() => ({ success: true })) };
      },
      pruneTokens: async () => {
        assert.fail("pruneTokens should not be called when all pushes succeed");
      },
    });

    assert.deepEqual(loadedUids, ["alice", "charlie"]);
    assert.equal(sentMessages.length, 2);
    assert.deepEqual(sentMessages[0].tokens, ["tok-a1", "tok-a2"]);
    assert.deepEqual(sentMessages[0].data, {
      type: "inbox_sync",
      groupId: "group-crew",
      recordType: "VideoEnvelope",
      recordId: "video-" + "a".repeat(64),
      recipientUid: "alice",
    });
    assert.deepEqual(sentMessages[1].tokens, ["tok-c1"]);
    assert.equal(sentMessages[1].data.recipientUid, "charlie");
    assert.deepEqual(result, {
      targetedUsers: 2,
      attemptedTokens: 3,
      deliveredCount: 3,
      prunedCount: 0,
    });
  });

  it("prunes UNREGISTERED and invalid tokens while preserving transient failures", async () => {
    const pruned = [];

    const result = await dispatchSilentPushForRecord({
      groupId: "group-2",
      recordType: "VideoEnvelope",
      recordId: "video-" + "b".repeat(64),
      recipientUids: ["alice", "charlie", "dana"],
      senderUid: "bob",
      loadDeviceTokens: async () => [
        { uid: "alice", tokenId: "a-valid", token: "tok-valid" },
        { uid: "charlie", tokenId: "c-unreg", token: "tok-unregistered" },
        { uid: "dana", tokenId: "d-invalid", token: "tok-invalid" },
        { uid: "dana", tokenId: "d-transient", token: "tok-transient" },
      ],
      sendMulticast: async (message) => ({
        responses: message.tokens.map((token) => {
          if (token === "tok-valid") return { success: true };
          if (token === "tok-unregistered") return { success: false, error: { code: "UNREGISTERED" } };
          if (token === "tok-invalid") {
            return { success: false, error: { code: "messaging/registration-token-not-registered" } };
          }
          return { success: false, error: { code: "messaging/internal-error" } };
        }),
      }),
      pruneTokens: async (stale) => {
        pruned.push(...stale);
      },
    });

    assert.deepEqual(result, {
      targetedUsers: 3,
      attemptedTokens: 4,
      deliveredCount: 1,
      prunedCount: 2,
    });
    assert.deepEqual(pruned, [
      { uid: "charlie", tokenId: "c-unreg", token: "tok-unregistered" },
      { uid: "dana", tokenId: "d-invalid", token: "tok-invalid" },
    ]);
  });

  it("is a no-op when recipient list is empty, self-only, or has no device tokens", async () => {
    let loaded = false;
    let sent = false;
    let pruned = false;

    const emptyRes = await dispatchSilentPushForRecord({
      groupId: "group-3",
      recordType: "Message",
      recordId: "MSG-EMPTY",
      recipientUids: ["bob"],
      senderUid: "bob",
      loadDeviceTokens: async () => {
        loaded = true;
        return [];
      },
      sendMulticast: async () => {
        sent = true;
        return { responses: [] };
      },
      pruneTokens: async () => {
        pruned = true;
      },
    });

    assert.deepEqual(emptyRes, { targetedUsers: 0, attemptedTokens: 0, deliveredCount: 0, prunedCount: 0 });
    assert.equal(loaded, false);
    assert.equal(sent, false);
    assert.equal(pruned, false);

    const noTokensRes = await dispatchSilentPushForRecord({
      groupId: "group-3",
      recordType: "Message",
      recordId: "MSG-NOTOKEN",
      recipientUids: ["alice"],
      senderUid: "bob",
      loadDeviceTokens: async () => [],
      sendMulticast: async () => {
        sent = true;
        return { responses: [] };
      },
      pruneTokens: async () => {
        pruned = true;
      },
    });

    assert.deepEqual(noTokensRes, { targetedUsers: 1, attemptedTokens: 0, deliveredCount: 0, prunedCount: 0 });
    assert.equal(sent, false);
    assert.equal(pruned, false);
  });

  it("wires 2nd-gen Firestore document creation triggers including group owner on VideoEnvelope and publicMessages", async () => {
    assert.equal(onMessageCreated.document, "groups/{groupId}/messages/{messageId}");
    assert.equal(onPublicMessageCreated.document, "publicMessages/{messageId}");
    assert.equal(onVideoEnvelopeCreated.document, "groups/{groupId}/videoEnvelopes/{envelopeId}");

    const deletedDevices = [];
    const sent = [];
    let aliceDeadToken = "tok-alice-dead";

    const deviceDocsByUid = {
      owner: [
        { id: "dev-owner", get: (k) => (k === "fcmToken" ? "tok-owner-1" : undefined) },
      ],
      alice: [
        { id: "dev-good", get: (k) => (k === "fcmToken" ? "tok-alice-good" : undefined) },
        { id: "dev-dead", get: (k) => (k === "fcmToken" ? aliceDeadToken : undefined) },
        { id: "dev-expired", get: (k) => (k === "fcmToken" ? "tok-alice-expired" : undefined) },
      ],
      charlie: [
        { id: "tok-charlie-id", get: () => undefined },
      ],
    };

    globalThis.__fpAdminMock = {
      apps: [{}],
      db: {
        runTransaction: async (run) => run({
          get: async (ref) => ref.get(),
          delete: async (ref) => ref.delete(),
        }),
        collection: (col) => ({
          doc: (id) => ({
            get: async () => ({
              exists: true,
              get: (field) => {
                if (col === "groups" && field === "ownerUid") return "owner";
                if (col === "groups" && field === "memberUids") return ["owner", "bob", "alice", "charlie"];
                if (col === "groups" && field === "userCount") return 4;
                if (col === "groups" && field === "members") {
                  return ["owner", "bob", "alice", "charlie"].map((uid) => ({
                    uid,
                    isOwner: uid === "owner",
                    isAccepted: true,
                  }));
                }
                return undefined;
              },
            }),
            collection: (sub) => {
              if (col === "users" && sub === "devices") {
                return {
                  get: async () => ({
                    docs: (deviceDocsByUid[id] ?? []).filter((doc) => !deletedDevices.includes(`${id}/${doc.id}`)),
                  }),
                  doc: (tokenId) => ({
                    id: tokenId,
                    get: async () => ({
                      id: tokenId,
                      exists: !deletedDevices.includes(`${id}/${tokenId}`),
                      get: (field) => {
                        if (deletedDevices.includes(`${id}/${tokenId}`)) return undefined;
                        return deviceDocsByUid[id]?.find((doc) => doc.id === tokenId)?.get(field);
                      },
                    }),
                    delete: async () => {
                      const path = `${id}/${tokenId}`;
                      if (!deletedDevices.includes(path)) deletedDevices.push(path);
                    },
                  }),
                };
              }
              if (col === "groups" && sub === "members") {
                return {
                  where: () => ({
                    // Mirror production: ownerUid is on the group doc, NOT in /members.
                    get: async () => ({
                      docs: ["bob", "alice", "charlie"].map((uid) => ({
                        id: uid,
                        exists: true,
                        get: (field) => field === "uid" ? uid : undefined,
                      })),
                    }),
                  }),
                };
              }
              throw new Error(`Unexpected subcollection ${col}/${id}/${sub}`);
            },
          }),
        }),
      },
      messaging: {
        sendEachForMulticast: async (message) => {
          sent.push(message);
          const responses = message.tokens.map((t) =>
            t === "tok-alice-dead" || t === "tok-alice-expired"
              ? { success: false, error: { code: "messaging/registration-token-not-registered" } }
              : { success: true },
          );
          if (message.tokens.includes("tok-alice-dead")) aliceDeadToken = "tok-alice-new";
          return { responses };
        },
      },
    };

    await onMessageCreated.run({
      params: { groupId: "g-1", messageId: "m-1" },
      data: { data: () => ({ creatorUid: "bob", recipientUid: "alice" }) },
    });

    await onVideoEnvelopeCreated.run({
      params: { groupId: "g-1", envelopeId: "video-" + "c".repeat(64) },
      data: { data: () => ({ creatorUid: "bob", groupId: "g-1" }) },
    });

    await onPublicMessageCreated.run({
      params: { messageId: "pub-1" },
      data: { data: () => ({ creatorUid: "bob", recipientRecordName: "charlie", groupId: "g-ro" }) },
    });

    assert.equal(sent.length, 5);
    assert.deepEqual(sent[0].data, {
      type: "inbox_sync",
      groupId: "g-1",
      recordType: "Message",
      recordId: "m-1",
      recipientUid: "alice",
    });
    assert.deepEqual(sent[0].android, { priority: "high", collapseKey: "inbox_sync", ttl: 86_400_000 });
    // Each account (owner first, then accepted members, excluding sender bob) receives a
    // separately addressed VideoEnvelope push; alice's re-registered token replaces the dead one.
    assert.deepEqual(sent[1].tokens, ["tok-owner-1"]);
    assert.equal(sent[1].data.recipientUid, "owner");
    assert.deepEqual(sent[2].tokens, ["tok-alice-good", "tok-alice-new"]);
    assert.deepEqual(sent[2].data, {
      type: "inbox_sync",
      groupId: "g-1",
      recordType: "VideoEnvelope",
      recordId: "video-" + "c".repeat(64),
      recipientUid: "alice",
    });
    assert.deepEqual(sent[3].tokens, ["tok-charlie-id"]);
    assert.equal(sent[3].data.recipientUid, "charlie");
    assert.deepEqual(sent[4].tokens, ["tok-charlie-id"]);
    assert.deepEqual(sent[4].data, {
      type: "inbox_sync",
      groupId: "g-ro",
      recordType: "Message",
      recordId: "pub-1",
      recipientUid: "charlie",
    });
    assert.deepEqual(deletedDevices, ["alice/dev-expired"]);
    assert.equal(aliceDeadToken, "tok-alice-new");
  });

  it("bounds fan-out batches and emits the same coalesced wakeup on trigger retries", async () => {
    const devices = Array.from({ length: 501 }, (_, i) => ({
      uid: "alice", tokenId: `device-${i}`, token: `token-${i}`,
    }));
    const sent = [];
    const params = {
      groupId: "group-capacity",
      recordType: "Message",
      recordId: "message-retry",
      recipientUids: ["alice"],
      senderUid: "bob",
      loadDeviceTokens: async () => devices,
      sendMulticast: async (message) => {
        sent.push(message);
        return { responses: message.tokens.map(() => ({ success: true })) };
      },
      pruneTokens: async () => assert.fail("successful deliveries must not prune tokens"),
    };

    const result = await dispatchSilentPushForRecord(params);
    assert.equal(result.deliveredCount, 501);
    assert.deepEqual(sent.map((message) => message.tokens.length), [500, 1]);
    assert.ok(sent.every((message) => message.android.collapseKey === "inbox_sync"));
    assert.deepEqual(sent[0].data, sent[1].data);

    await dispatchSilentPushForRecord(params);
    assert.equal(sent.length, 4);
    assert.deepEqual(sent[2], sent[0]);
    assert.deepEqual(sent[3], sent[1]);
  });
});


describe("Group roster and recipient validation", () => {
  const snap = (id, fields, exists = true) => ({ id, exists, get: (field) => fields[field] });
  const group = snap("g-1", {
    ownerUid: "owner",
    memberUids: ["owner", "alice", "bob"],
    userCount: 3,
    members: ["owner", "alice", "bob"].map((uid) => ({ uid, isOwner: uid === "owner", isAccepted: true })),
  });
  const members = ["alice", "bob"].map((uid) => snap(uid, { uid }));

  it("requires accepted member documents, roster entries and member IDs to agree", () => {
    assert.deepEqual(resolveGroupParticipantIds(group, members).sort(), ["alice", "bob", "owner"]);
    assert.throws(() => resolveGroupParticipantIds(group, members.slice(0, 1)), /differ/);
    const changedRoster = snap("g-1", {
      ...Object.fromEntries(["ownerUid", "memberUids", "userCount"].map((key) => [key, group.get(key)])),
      members: [
        { uid: "owner", isOwner: true, isAccepted: true },
        { uid: "alice", isOwner: false, isAccepted: true },
        { uid: "someone-else", isOwner: false, isAccepted: true },
      ],
    });
    assert.throws(() => resolveGroupParticipantIds(changedRoster, members), /differ/);
    assert.throws(() => resolveGroupParticipantIds(snap("g-1", {}, false), members), /active/);
  });

  it("rejects non-member senders and delivery addresses before push dispatch", () => {
    assert.deepEqual(validatedNotificationRecipients({
      participants: ["owner", "alice", "bob"], senderUid: "alice", requestedUids: ["owner", "bob"],
    }), ["owner", "bob"]);
    assert.throws(() => validatedNotificationRecipients({
      participants: ["owner", "alice"], senderUid: "mallory", requestedUids: ["owner"],
    }), /Sender/);
    assert.throws(() => validatedNotificationRecipients({
      participants: ["owner", "alice"], senderUid: "alice", requestedUids: ["mallory"],
    }), /Recipient/);
  });
});

describe("Delivery-gated media cleanup", () => {
  function manifestFor(receiptIds) {
    return Buffer.from(JSON.stringify({
      packets: Object.fromEntries(receiptIds.map((id, index) => [index === 0 ? "alice" : `member-${index}`, {
        receiptHash: createHash("sha256").update(id).digest().toString("base64"),
      }])),
    }));
  }

  function fixture({
    parentExists = true,
    receiptIds = ["receipt-alice"],
    deliveredReceiptIds = receiptIds,
    otherReceipts = () => [],
    manifest = manifestFor(receiptIds),
  } = {}) {
    const envelopeId = "video-" + createHash("sha256").update(manifest).digest("hex");
    const envelopeRef = {
      id: envelopeId,
      kind: "envelope",
      get: async () => ({
        exists: parentExists,
        data: () => ({
          videoManifest: manifest,
          expectedReceiptHashes: receiptIds.map((id) => createHash("sha256").update(id).digest("hex")),
          ciphertextStoragePath: `groups/g-1/video-envelopes/${envelopeId}/custom-location.bin`,
        }),
      }),
      collection: (name) => {
        assert.equal(name, "receipts");
        return { get: async () => ({ docs: [] }) };
      },
    };
    const receiptRefs = deliveredReceiptIds.map((id) => ({ id, path: `groups/g-1/videoReceipts/${id}`, kind: "receipt" }));
    const receiptDocs = [
      ...receiptRefs.map((ref) => ({
        id: ref.id,
        ref,
        data: () => ({ envelopeId, videoReference: envelopeId, groupId: "g-1" }),
      })),
      ...otherReceipts(envelopeId).map(({ id, data }) => ({
        id,
        ref: { id, path: `groups/g-1/videoReceipts/${id}`, kind: "receipt" },
        data: () => data,
      })),
    ];
    const receiptQueries = [];
    const commits = [];
    const deletedFiles = [];
    const groupRef = {
      collection: (name) => {
        if (name === "videoEnvelopes") {
          return { doc: () => envelopeRef };
        }
        if (name === "videoReceipts") {
          return {
            // Honors the equality filter like Firestore, so a receipt is returned for any field that matches.
            where: (field, operator, value) => {
              assert.equal(operator, "==");
              receiptQueries.push([field, value]);
              return { get: async () => ({ docs: receiptDocs.filter((doc) => doc.data()[field] === value) }) };
            },
          };
        }
        throw new Error(`Unexpected collection ${name}`);
      },
    };
    const db = {
      collection: (name) => {
        assert.equal(name, "groups");
        return { doc: (id) => {
          assert.equal(id, "g-1");
          return groupRef;
        } };
      },
      batch: () => {
        const refs = [];
        return {
          delete: (ref) => refs.push(ref),
          commit: async () => { commits.push(refs); },
        };
      },
    };
    const bucket = {
      file: (path) => ({
        delete: async (options) => {
          assert.deepEqual(options, { ignoreNotFound: true });
          deletedFiles.push(path);
        },
      }),
    };
    return { db, bucket, envelopeRef, receiptRefs, envelopeId, commits, deletedFiles, manifest, receiptQueries };
  }

  it("derives expected hashes from a content-addressed signed manifest", () => {
    const manifest = manifestFor(["receipt-alice", "receipt-bob"]);
    const envelopeId = "video-" + createHash("sha256").update(manifest).digest("hex");
    const expected = expectedReceiptHashes(envelopeId, { videoManifest: manifest });
    assert.deepEqual([...expected].sort(), ["receipt-alice", "receipt-bob"].map((id) => createHash("sha256").update(id).digest("hex")).sort());
    assert.equal(expectedReceiptHashes("video-" + "0".repeat(64), { videoManifest: manifest }), null);
    assert.equal(expectedReceiptHashes(envelopeId, {
      videoManifest: manifest,
      expectedReceiptHashes: ["0".repeat(64)],
    }), null);
  });

  // androidManifest — sealed by Android VideoEnvelopeCodec (binary plist, 8-byte refs) for one synthetic recipient
  const androidManifest = Buffer.from([
    "YnBsaXN0MDDXAAAAAAAAAAEAAAAAAAAAAwAAAAAAAAAEAAAAAAAAAAYAAAAAAAAACAAAAAAAAAAKAAAAAAAAABgAAAAAAAAAAgAA",
    "AAAAAAADAAAAAAAAAAUAAAAAAAAABwAAAAAAAAAJAAAAAAAAAAsAAAAAAAAAGVd2ZXJzaW9uEwAAAAAAAAABVWdyb3VwXxAQc2Vu",
    "ZGVyU2lnbmluZ0tleU8QIDSr5q0ydWizIFxsvgPXKdZ4d3BkyHs2EVol5GnNhupiXG5vdGlmaWNhdGlvbl1BbmRyb2lkIHZpZGVv",
    "XmNpcGhlcnRleHRIYXNoTxAgUMUqCG6go5tQkV6fNEd+Gjhh59CfdDYRaP72kK7zqPlXcGFja2V0c9EAAAAAAAAADAAAAAAAAAAN",
    "VWFsaWNl0gAAAAAAAAAOAAAAAAAAABYAAAAAAAAADwAAAAAAAAAXV3dyYXBwZWTTAAAAAAAAABAAAAAAAAAAEgAAAAAAAAAUAAAA",
    "AAAAABEAAAAAAAAAEwAAAAAAAAAVXxAWZXBoZW1lcmFsUHVibGljS2V5RGF0YU8QIK2hsviP/KFq8a7gCh6kpZ+Jq3I4oGMtzSWM",
    "/keGzttfXmNpcGhlcnRleHREYXRhTxDl9iYUHsE3kTa2G64cxcXi+QCvCVB6+KooeoRmATQIsKXtZErs31RdoGB3nJGxKZD3Wol/",
    "hOIrJ7TeEzDtn6uKMJR7blQoUMA42Dkw8if/M2PVD+2yyssaxDfBb8Rgg6mI9B3yFc+Ty2Q8Gver0LssSJ0QodY9vX0XJ9/xMEFM",
    "2qICizh82zMpD+8RiC/QZdpUR2c6DTHFYj0MUMk/EJO3lrxid9WIhfelLFlRC02LYWvG4dn31kQEk+U+ViILodohDRUDOiA7iXVf",
    "w5PXpzv69K7HcNeXmt/lYLcY1bgJZGRx5KEBIF1zaWduYXR1cmVEYXRhTxBAy3ryG8I7NY1xaeg1M9rNF3EeNUxpiLHNFDcuZaoW",
    "ulSmcAyq4xOiotrW4mAOA/cZWyl30i8XszzWhYyTugf3BVtyZWNlaXB0SGFzaE8QICNYorPpvF+chWyiFQJ8U7DNbxbD0BB7zLp4",
    "L6tGPAWUWGFhZEJvdW5kCQAAAAAAAAAIAAAAAAAAAHkAAAAAAAAAgQAAAAAAAACKAAAAAAAAAJAAAAAAAAAAowAAAAAAAADGAAAA",
    "AAAAANMAAAAAAAAA4QAAAAAAAADwAAAAAAAAARMAAAAAAAABGwAAAAAAAAEsAAAAAAAAATIAAAAAAAABUwAAAAAAAAFbAAAAAAAA",
    "AYwAAAAAAAABpQAAAAAAAAHIAAAAAAAAAdcAAAAAAAACvwAAAAAAAALNAAAAAAAAAxAAAAAAAAADHAAAAAAAAAM/AAAAAAAAA0gA",
    "AAAAAAAICAAAAAAAAAAaAAAAAAAAAAAAAAAAAAADSQ==",
  ].join(""), "base64");
  // appleManifest — CoreFoundation binary plist (1-byte refs, UTF-16 group) with two synthetic packets
  const appleManifest = Buffer.from([
    "YnBsaXN0MDDXAQIDBAUGBwgJCgsMDQ5eY2lwaGVydGV4dEhhc2hYYWFkQm91bmRcbm90aWZpY2F0aW9uV3ZlcnNpb25VZ3JvdXBf",
    "EBBzZW5kZXJTaWduaW5nS2V5V3BhY2tldHNPECBmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZglsAFMAeQBuAHQAaABl",
    "AHQAaQBjACDYPN8NEAFoAGcAcgBvAHUAcAAtZ3FOrE8QIFVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVV0g8QERxVYWxp",
    "Y2VTYm9i0hITFBtXd3JhcHBlZFtyZWNlaXB0SGFzaNMVFhcYGRpfEBZlcGhlbWVyYWxQdWJsaWNLZXlEYXRhXXNpZ25hdHVyZURh",
    "dGFeY2lwaGVydGV4dERhdGFPEB4RERERERERERERERERERERERERERERERERERERERFEMzMzM0QiIiIiTxAg3Vk17Lq12rdVN8YU",
    "SbTLN8OIi3KZhRiNGLREXEaBEYXSEhMdIdMVFhceHyBPEB4RERERERERERERERERERERERERERERERERERERERFEMzMzM0QiIiIi",
    "TxAg+Djra5ruEymev6EFJ28kNbnBqvTh42MJwOeHD5WaOU8ACAAXACYALwA8AEQASgBdAGUAiACJAKIApAC1ANgA3QDjAOcA7AD0",
    "AQABBwEgAS4BPQFeAWMBaAGLAZABlwG4Ab0BwgAAAAAAAAIBAAAAAAAAACIAAAAAAAAAAAAAAAAAAAHl",
  ].join(""), "base64");
  const androidReceiptId = "receipt-D17696F0-2AA7-4A47-8D45-230A4414ABC4";
  const appleReceiptIds = ["receipt-11111111-2222-4333-8444-555555555555", "receipt-AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE"];
  const hashOf = (id) => createHash("sha256").update(id).digest("hex");

  it("derives expected hashes from Apple and Android binary-plist manifests", () => {
    for (const [manifest, receiptIds] of [[androidManifest, [androidReceiptId]], [appleManifest, appleReceiptIds]]) {
      const envelopeId = "video-" + createHash("sha256").update(manifest).digest("hex");
      const asBlob = { toBuffer: () => Buffer.from(manifest) };
      for (const videoManifest of [manifest, manifest.toString("base64"), asBlob]) {
        assert.deepEqual([...expectedReceiptHashes(envelopeId, { videoManifest })].sort(), receiptIds.map(hashOf).sort());
      }
      assert.deepEqual([...expectedReceiptHashes(envelopeId, {
        videoManifest: manifest, expectedReceiptHashes: receiptIds.map(hashOf),
      })].sort(), receiptIds.map(hashOf).sort());
      assert.equal(expectedReceiptHashes(envelopeId, {
        videoManifest: manifest, expectedReceiptHashes: [hashOf("receipt-other")],
      }), null);
    }
    const apple = parseBinaryPropertyList(appleManifest);
    assert.equal(apple.group, "group-東京");
    assert.equal(apple.notification, "Synthetic 🌍");
    assert.equal(apple.version, 1);
    assert.equal(apple.aadBound, true);
    assert.equal(parseBinaryPropertyList(androidManifest).notification, "Android video");
    const truncated = androidManifest.subarray(0, androidManifest.length - 40);
    assert.equal(expectedReceiptHashes("video-" + createHash("sha256").update(truncated).digest("hex"), { videoManifest: truncated }), null);
  });

  it("purges an Android binary-plist envelope once its recipient's receipt arrives", async () => {
    const pending = fixture({ manifest: androidManifest, receiptIds: [androidReceiptId], deliveredReceiptIds: [] });
    assert.deepEqual(await cleanupCompletedVideoEnvelope({ db: pending.db, bucket: pending.bucket, groupId: "g-1", envelopeId: pending.envelopeId }),
      { status: "pending", deletedReceipts: 0 });
    const f = fixture({ manifest: androidManifest, receiptIds: [androidReceiptId] });
    assert.deepEqual(await cleanupCompletedVideoEnvelope({ db: f.db, bucket: f.bucket, groupId: "g-1", envelopeId: f.envelopeId }),
      { status: "deleted", deletedReceipts: 1 });
    assert.deepEqual(f.deletedFiles, [`groups/g-1/video-envelopes/${f.envelopeId}/custom-location.bin`]);
  });

  it("confines legacy deletion to the envelope's own group and record", () => {
    assert.equal(ownedLegacyVideoPath("g-1", "video-1", "groups/g-1/video-envelopes/video-1/asset.bin"),
      "groups/g-1/video-envelopes/video-1/asset.bin");
    assert.equal(ownedLegacyVideoPath("g-1", "video-1", "drive:synthetic"), null);
    assert.equal(ownedLegacyVideoPath("g-1", "video-1", "groups/other/videoEnvelopes/video-1.bin"), undefined);
    assert.equal(ownedLegacyVideoPath("g-1", "video-1", "groups/g-1/videoEnvelopes/video-2.bin"), undefined);
  });

  it("places the parent in the first batch before receipts across batch boundaries", () => {
    const receipts = Array.from({ length: 452 }, (_, index) => `receipt-${index}`);
    const batches = parentFirstCleanupBatches("video-parent", receipts);
    assert.equal(batches.length, 2);
    assert.equal(batches[0][0], "video-parent");
    assert.equal(batches[0].length, 450);
    assert.deepEqual(batches[1], receipts.slice(449));
  });

  it("deletes only the matching receipt set and actual legacy blob after complete delivery", async () => {
    const f = fixture();
    const result = await cleanupCompletedVideoEnvelope({ db: f.db, groupId: "g-1", envelopeId: f.envelopeId, bucket: f.bucket });
    assert.deepEqual(result, { status: "deleted", deletedReceipts: 1 });
    assert.deepEqual(f.deletedFiles, [`groups/g-1/video-envelopes/${f.envelopeId}/custom-location.bin`]);
    assert.equal(f.commits.length, 1);
    assert.deepEqual(f.commits[0], [f.envelopeRef, ...f.receiptRefs]);
  });

  it("preserves media when any expected receipt is absent", async () => {
    const f = fixture({ receiptIds: ["receipt-alice", "receipt-bob"], deliveredReceiptIds: ["receipt-alice"] });
    const pending = await cleanupCompletedVideoEnvelope({
      db: f.db,
      groupId: "g-1",
      envelopeId: f.envelopeId,
      bucket: f.bucket,
    });
    assert.equal(pending.status, "pending");
    assert.equal(f.commits.length, 0);
    assert.equal(f.deletedFiles.length, 0);
  });

  it("cleans only receipts for a missing parent and leaves unrelated receipts untouched", async () => {
    const otherEnvelope = `video-${"d".repeat(64)}`;
    const f = fixture({
      parentExists: false,
      receiptIds: ["receipt-orphan"],
      otherReceipts: (envelopeId) => [
        // A receipt for another envelope in the same group.
        { id: "receipt-unrelated", data: { envelopeId: otherEnvelope, videoReference: otherEnvelope, groupId: "g-1" } },
        // A legacy receipt whose videoReference names this envelope but whose envelopeId is another one:
        // the videoReference query returns it, and it must still be preserved.
        { id: "receipt-cross-referenced", data: { envelopeId: otherEnvelope, videoReference: envelopeId, groupId: "g-1" } },
      ],
    });
    const result = await cleanupCompletedVideoEnvelope({ db: f.db, groupId: "g-1", envelopeId: f.envelopeId, bucket: f.bucket });
    assert.deepEqual(result, { status: "missingParent", deletedReceipts: 1 });
    assert.deepEqual(f.commits, [[f.receiptRefs[0]]]);
    const deletedIds = f.commits.flat().map((ref) => ref.id);
    assert.ok(!deletedIds.includes("receipt-unrelated"));
    assert.ok(!deletedIds.includes("receipt-cross-referenced"));
    assert.deepEqual(f.receiptQueries.sort(), [["envelopeId", f.envelopeId], ["videoReference", f.envelopeId]]);
    assert.equal(f.deletedFiles.length, 0);
  });

  it("recursively removes dependent group records, invitations, public messages and legacy blobs", async () => {
    const calls = [];
    const groupRef = { path: "groups/g-1", get: async () => ({ exists: false }) };
    const inviteRef = { path: "invites/invite-1" };
    const messageRef = { path: "publicMessages/public-1" };
    const db = {
      collection: (name) => ({
        where: (field, operator, groupId) => ({
          get: async () => {
            assert.equal(field, "groupId");
            assert.equal(operator, "==");
            assert.equal(groupId, "g-1");
            return {
              docs: name === "invites"
                ? [{ id: "invite-1", ref: inviteRef, data: () => ({ revoked: false }) }]
                : [{ id: "public-1", ref: messageRef, data: () => ({
                  ciphertextStoragePath: "groups/public/messages/public-1/custom.dat",
                }) }],
            };
          },
        }),
      }),
      batch: () => {
        const ops = [];
        return {
          update: (ref, data) => ops.push(["update", ref, data.revoked]),
          delete: (ref) => ops.push(["delete", ref]),
          commit: async () => calls.push(["batch", ops]),
        };
      },
      recursiveDelete: async (ref) => calls.push(["records", ref]),
    };
    const bucket = {
      deleteFiles: async (options) => calls.push(["files", options.prefix]),
      file: (path) => ({ delete: async () => calls.push(["blob", path]) }),
    };
    await cleanupDeletedGroup({ db, groupRef, groupId: "g-1", bucket });
    assert.deepEqual(calls, [
      ["batch", [["update", inviteRef, true]]],
      ["blob", "groups/public/messages/public-1/custom.dat"],
      ["batch", [["delete", messageRef]]],
      ["records", groupRef],
      ["files", "groups/g-1/"],
    ]);
    assert.equal(onGroupDeleted.document, "groups/{groupId}");
    assert.equal(onGroupUpdated.document, "groups/{groupId}");
    assert.equal(onVideoReceiptCreated.document, "groups/{groupId}/videoReceipts/{receiptId}");
    assert.equal(onNestedVideoReceiptCreated.document, "groups/{groupId}/videoEnvelopes/{envelopeId}/receipts/{receiptId}");
  });

  it("rejects exponential DAG binary-plist bombs and reserved groupId public", async () => {
    // Craft a 17-object DAG bplist00: objects 0..15 are 4-element arrays referencing i+1 four times.
    const bodyParts = [Buffer.from("bplist00", "latin1")];
    const offsets = [];
    let cursor = 8;
    for (let i = 0; i < 16; i += 1) {
      offsets.push(cursor);
      const entry = Buffer.from([0xa4, i + 1, i + 1, i + 1, i + 1]);
      bodyParts.push(entry);
      cursor += entry.length;
    }
    offsets.push(cursor);
    bodyParts.push(Buffer.from([0x08]));
    cursor += 1;
    const tableOffset = cursor;
    bodyParts.push(Buffer.from(offsets));
    const trailer = Buffer.alloc(32);
    trailer[6] = 1; // offsetSize
    trailer[7] = 1; // refSize
    trailer.writeBigUInt64BE(17n, 8);
    trailer.writeBigUInt64BE(0n, 16);
    trailer.writeBigUInt64BE(BigInt(tableOffset), 24);
    bodyParts.push(trailer);
    const bomb = Buffer.concat(bodyParts);
    assert.throws(() => parseBinaryPropertyList(bomb), /nesting|limit/i);
    assert.equal(
      expectedReceiptHashes("video-" + createHash("sha256").update(bomb).digest("hex"), { videoManifest: bomb }),
      null,
    );

    // Reserved groupId "public" is rejected before touching Storage or Firestore.
    await assert.rejects(
      () => cleanupDeletedGroup({ db: {}, groupRef: {}, groupId: "public" }),
      /reserved group ID public/,
    );
  });

  it("intersects departed recipients for VideoEnvelope pushes and cleans up envelopes after member departure", async () => {
    assert.deepEqual(validatedNotificationRecipients({
      participants: ["owner", "alice", "bob"],
      senderUid: "owner",
      requestedUids: ["alice", "bob", "departed-dave"],
      allowDepartedRecipients: true,
    }), ["alice", "bob"]);

    // Video envelope addressed to alice + bob; only alice delivered receipt; bob departs -> cleanup succeeds.
    const manifest = manifestFor(["receipt-alice", "receipt-bob"]);
    const f = fixture({
      manifest,
      receiptIds: ["receipt-alice", "receipt-bob"],
      deliveredReceiptIds: ["receipt-alice"],
    });
    const pendingBefore = await cleanupCompletedVideoEnvelope({
      db: f.db, groupId: "g-1", envelopeId: f.envelopeId, bucket: f.bucket,
    });
    assert.equal(pendingBefore.status, "pending");
    const afterDeparture = await cleanupCompletedVideoEnvelope({
      db: f.db,
      groupId: "g-1",
      envelopeId: f.envelopeId,
      bucket: () => { throw Object.assign(new Error("Bucket not found"), { code: 404 }); },
      activeParticipantUids: new Set(["owner", "alice"]),
    });
    assert.equal(afterDeparture.status, "deleted");
    assert.equal(typeof cleanupVideoEnvelopesForActiveParticipants, "function");
  });
});
