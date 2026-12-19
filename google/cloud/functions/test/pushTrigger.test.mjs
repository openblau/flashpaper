import assert from "node:assert/strict";
import { register } from "node:module";
import { describe, it } from "node:test";

// Mock the trigger entry point's direct imports only. The Functions SDK also
// imports firebase-admin/app internally and needs its complete ESM exports.
const virtualFirebaseLoader = `
export async function resolve(specifier, context, nextResolve) {
  if (context.parentURL !== ${JSON.stringify(new URL("../dist/index.js", import.meta.url).href)}) {
    return nextResolve(specifier, context);
  }
  if (specifier === "firebase-functions/v2/firestore" || ["firebase-admin/app", "firebase-admin/firestore", "firebase-admin/messaging"].includes(specifier)) {
    return { shortCircuit: true, url: "virtual:" + specifier };
  }
  return nextResolve(specifier, context);
}
export async function load(url, context, nextLoad) {
  if (url === "virtual:firebase-functions/v2/firestore") {
    return {
      shortCircuit: true,
      format: "module",
      source: "export const onDocumentCreated = (document, run) => ({ document, run });",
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
      source: "export const getFirestore = () => globalThis.__fpAdminMock.db;",
    };
  }
  if (url === "virtual:firebase-admin/messaging") {
    return {
      shortCircuit: true,
      format: "module",
      source: "export const getMessaging = () => globalThis.__fpAdminMock.messaging;",
    };
  }
  return nextLoad(url, context);
}
`;

register(`data:text/javascript,${encodeURIComponent(virtualFirebaseLoader)}`);

const { dispatchSilentPushForRecord, onMessageCreated, onPublicMessageCreated, onVideoEnvelopeCreated } = await import("../dist/index.js");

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
        return { responses: [{ success: true }, { success: true }, { success: true }] };
      },
      pruneTokens: async () => {
        assert.fail("pruneTokens should not be called when all pushes succeed");
      },
    });

    assert.deepEqual(loadedUids, ["alice", "charlie"]);
    assert.equal(sentMessages.length, 1);
    assert.deepEqual(sentMessages[0].tokens, ["tok-a1", "tok-a2", "tok-c1"]);
    assert.deepEqual(sentMessages[0].data, {
      type: "inbox_sync",
      groupId: "group-crew",
      recordType: "VideoEnvelope",
      recordId: "video-" + "a".repeat(64),
    });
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
      sendMulticast: async () => ({
        responses: [
          { success: true },
          { success: false, error: { code: "UNREGISTERED" } },
          { success: false, error: { code: "messaging/registration-token-not-registered" } },
          { success: false, error: { code: "messaging/internal-error" } },
        ],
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
              get: (field) => {
                if (col === "groups" && field === "ownerUid") return "owner";
                if (col === "groups" && field === "memberUids") return ["owner", "bob", "alice", "charlie"];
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
                    get: async () => ({ docs: [{ id: "bob" }, { id: "alice" }, { id: "charlie" }] }),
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
      data: { data: () => ({ creatorUid: "bob" }) },
    });

    await onPublicMessageCreated.run({
      params: { messageId: "pub-1" },
      data: { data: () => ({ creatorUid: "bob", recipientRecordName: "charlie", groupId: "g-ro" }) },
    });

    assert.equal(sent.length, 3);
    assert.deepEqual(sent[0].data, {
      type: "inbox_sync",
      groupId: "g-1",
      recordType: "Message",
      recordId: "m-1",
    });
    assert.deepEqual(sent[0].android, { priority: "high", collapseKey: "inbox_sync", ttl: 86_400_000 });
    // Group owner + accepted members (excluding sender bob) ALL receive the VideoEnvelope push!
    assert.deepEqual(sent[1].tokens, ["tok-alice-good", "tok-alice-new", "tok-charlie-id", "tok-owner-1"]);
    assert.deepEqual(sent[1].data, {
      type: "inbox_sync",
      groupId: "g-1",
      recordType: "VideoEnvelope",
      recordId: "video-" + "c".repeat(64),
    });
    assert.deepEqual(sent[2].tokens, ["tok-charlie-id"]);
    assert.deepEqual(sent[2].data, {
      type: "inbox_sync",
      groupId: "g-ro",
      recordType: "Message",
      recordId: "pub-1",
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
