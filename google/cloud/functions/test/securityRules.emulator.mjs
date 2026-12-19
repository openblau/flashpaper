import assert from "node:assert/strict";
import { before, describe, it } from "node:test";

const project = "demo-flashpaper";
const firestoreHost = process.env.FIRESTORE_EMULATOR_HOST;
const authHost = process.env.FIREBASE_AUTH_EMULATOR_HOST;
for (const host of [firestoreHost, authHost]) {
  assert.match(host ?? "", /^(127\.0\.0\.1|localhost):\d+$/, "Rules tests require loopback emulators");
}
const documentRoot = `http://${firestoreHost}/v1/projects/${project}/databases/(default)/documents`;
const authRoot = `http://${authHost}/identitytoolkit.googleapis.com/v1`;
const users = {};
let sequence = 0;

function id(prefix) {
  sequence += 1;
  return `${prefix}-${sequence}`;
}

function field(value) {
  if (value === null) return { nullValue: null };
  if (typeof value === "string") return { stringValue: value };
  if (typeof value === "boolean") return { booleanValue: value };
  if (typeof value === "number") return { integerValue: String(value) };
  if (value instanceof Uint8Array) return { bytesValue: Buffer.from(value).toString("base64") };
  if (Array.isArray(value)) return { arrayValue: { values: value.map(field) } };
  if (typeof value === "object" && typeof value.seconds === "number") {
    return { timestampValue: new Date(value.seconds * 1000).toISOString() };
  }
  if (typeof value === "object") return { mapValue: { fields: fields(value) } };
  throw new Error(`Unsupported fixture value ${value}`);
}

function fields(value) {
  return Object.fromEntries(Object.entries(value).map(([key, entry]) => [key, field(entry)]));
}

function documentName(path) {
  return `projects/${project}/databases/(default)/documents/${path}`;
}

function write(path, value) {
  return {
    update: { name: documentName(path), fields: fields(value) },
    updateMask: { fieldPaths: Object.keys(value) },
  };
}

function serverTimestamp(path, fieldPath) {
  return {
    transform: {
      document: documentName(path),
      fieldTransforms: [{ fieldPath, setToServerValue: "REQUEST_TIME" }],
    },
  };
}

async function commit(token, writes, expected = 200) {
  const response = await fetch(`${documentRoot}:commit`, {
    method: "POST",
    headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
    body: JSON.stringify({ writes }),
  });
  const body = await response.text();
  assert.equal(response.status, expected, body);
  return body;
}

async function get(token, path, expected = 200) {
  const response = await fetch(`${documentRoot}/${path}`, {
    headers: { Authorization: `Bearer ${token}` },
  });
  const body = await response.text();
  assert.equal(response.status, expected, body);
  return body;
}

async function runQuery(token, structuredQuery, expected = 200) {
  const response = await fetch(`${documentRoot}:runQuery`, {
    method: "POST",
    headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
    body: JSON.stringify({ structuredQuery }),
  });
  const body = await response.text();
  assert.equal(response.status, expected, body);
  return expected === 200 ? JSON.parse(body).filter((entry) => entry.document).map((entry) => entry.document.name) : [];
}

function equalityFilter(fieldPath, value) {
  return { fieldFilter: { field: { fieldPath }, op: "EQUAL", value: field(value) } };
}

function acceptedMembershipQuery(uid) {
  return {
    from: [{ collectionId: "members", allDescendants: true }],
    where: { compositeFilter: { op: "AND", filters: [equalityFilter("uid", uid), equalityFilter("isAccepted", true)] } },
  };
}

function member(uid, owner = false, displayName = uid) {
  return { uid, displayName, isOwner: owner, isAccepted: true };
}

async function createGroup(groupId, extra = {}, expected = 200) {
  await commit(users.owner.token, [write(`groups/${groupId}`, {
    ownerUid: users.owner.uid,
    name: "Synthetic Group",
    memberUids: [users.owner.uid],
    members: [member(users.owner.uid, true, "Owner")],
    userCount: 1,
    publicPermission: "readWrite",
    isReadOnly: false,
    hasActiveInvite: false,
    ...extra,
  })], expected);
}

async function createInvite(token, groupId, extra = {}, expected = 200) {
  await commit(users.owner.token, [write(`invites/${token}`, {
    token,
    groupId,
    groupName: "Synthetic Group",
    ownerUid: users.owner.uid,
    revoked: false,
    expiresAtEpochMs: Date.now() + 3_600_000,
    ...extra,
  })], expected);
}

async function join({ groupId, inviteToken, user, memberUids, members, tokenInMember = false, expected = 200 }) {
  const fields = {
    ...member(user.uid, false, user.uid),
    permission: "readWrite",
    driveEmail: `${user.uid}@example.invalid`,
  };
  if (tokenInMember) fields.inviteToken = inviteToken;
  return commit(user.token, [
    write(`groups/${groupId}/members/${user.uid}`, fields),
    write(`groups/${groupId}/members/${user.uid}/inviteProof/current`, { inviteToken }),
    write(`groups/${groupId}`, {
      memberUids: [...memberUids, user.uid],
      members: [...members, member(user.uid, false, user.uid)],
      userCount: memberUids.length + 1,
      rosterChangeUid: user.uid,
      updatedAtEpochMs: 1,
    }),
  ], expected);
}

before(async () => {
  for (const name of ["owner", "alice", "bob", "mallory"]) {
    const response = await fetch(`${authRoot}/accounts:signUp?key=synthetic-api-key`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ returnSecureToken: true }),
    });
    const body = await response.json();
    assert.equal(response.status, 200, JSON.stringify(body));
    users[name] = { token: body.idToken, uid: body.localId };
  }
});

describe("Firestore group and invitation rules", () => {
  it("accepts exact single-member joins while keeping invitation proofs private", async () => {
    const groupId = id("join-group");
    const inviteToken = id("invite-token");
    await createGroup(groupId, { hasActiveInvite: true });
    await createInvite(inviteToken, groupId);
    await join({
      groupId,
      inviteToken,
      user: users.alice,
      memberUids: [users.owner.uid],
      members: [member(users.owner.uid, true, "Owner")],
    });

    await get(users.owner.token, `groups/${groupId}/members/${users.alice.uid}/inviteProof/current`);
    await get(users.alice.token, `groups/${groupId}/members/${users.alice.uid}/inviteProof/current`);
    await get(users.bob.token, `groups/${groupId}/members/${users.alice.uid}/inviteProof/current`, 403);
    await get(users.alice.token, `groups/${groupId}/members/${users.alice.uid}`);

    await commit(users.alice.token, [write(`groups/${groupId}/members/${users.alice.uid}`, {
      ...member(users.alice.uid),
      permission: "readWrite",
      inviteToken,
    })], 403);

    await commit(users.owner.token, [
      { delete: documentName(`groups/${groupId}/members/${users.alice.uid}/inviteProof/current`) },
      { delete: documentName(`groups/${groupId}/members/${users.alice.uid}`) },
      { delete: documentName(`invites/${inviteToken}`) },
      write(`groups/${groupId}`, {
        memberUids: [users.owner.uid],
        members: [member(users.owner.uid, true, "Owner")],
        userCount: 1,
        rosterChangeUid: users.alice.uid,
        hasActiveInvite: false,
      }),
    ]);
    await get(users.owner.token, `groups/${groupId}/members/${users.alice.uid}`, 404);
  });

  it("rejects roster edits or invite credentials belonging to anyone but the changing member", async () => {
    const groupId = id("delta-group");
    const inviteToken = id("invite-token");
    const original = member(users.owner.uid, true, "Owner");
    await createGroup(groupId, { hasActiveInvite: true });
    await createInvite(inviteToken, groupId);
    await commit(users.alice.token, [
      write(`groups/${groupId}/members/${users.alice.uid}`, {
        ...member(users.alice.uid), permission: "readWrite",
      }),
      write(`groups/${groupId}/members/${users.alice.uid}/inviteProof/current`, { inviteToken }),
      write(`groups/${groupId}`, {
        memberUids: [users.owner.uid, users.alice.uid],
        members: [{ ...original, displayName: "Compromised" }, member(users.alice.uid)],
        userCount: 2,
        rosterChangeUid: users.alice.uid,
      }),
    ], 403);

    await join({
      groupId,
      inviteToken,
      user: users.alice,
      memberUids: [users.owner.uid],
      members: [original],
      tokenInMember: true,
      expected: 403,
    });
  });

  it("requires an active parent group for every membership decision", async () => {
    const groupId = id("orphan-group");
    const inviteToken = id("invite-token");
    await createGroup(groupId, { hasActiveInvite: true });
    await createInvite(inviteToken, groupId);
    await commit(users.owner.token, [{ delete: documentName(`groups/${groupId}`) }]);
    await join({
      groupId,
      inviteToken,
      user: users.alice,
      memberUids: [users.owner.uid],
      members: [member(users.owner.uid, true, "Owner")],
      expected: 403,
    });
  });

  it("uses server issue time and rejects expiry rewrites, reactivation and inconsistent expiry fields", async () => {
    const groupId = id("clock-group");
    const serverToken = id("server-invite");
    await createGroup(groupId, { hasActiveInvite: true });
    await commit(users.owner.token, [
      write(`invites/${serverToken}`, {
        token: serverToken,
        groupId,
        ownerUid: users.owner.uid,
        revoked: false,
        lifetimeMs: 86_400_000,
      }),
      serverTimestamp(`invites/${serverToken}`, "createdAt"),
    ]);
    await join({
      groupId,
      inviteToken: serverToken,
      user: users.alice,
      memberUids: [users.owner.uid],
      members: [member(users.owner.uid, true, "Owner")],
    });

    const revokedToken = id("revoked-invite");
    await createInvite(revokedToken, groupId);
    await commit(users.owner.token, [write(`invites/${revokedToken}`, {
      revoked: true,
      updatedAtEpochMs: 2,
    })]);
    await commit(users.owner.token, [write(`invites/${revokedToken}`, { revoked: false })], 403);
    await commit(users.owner.token, [write(`invites/${revokedToken}`, { expiresAtEpochMs: Date.now() + 86_400_000 })], 403);
    await commit(users.owner.token, [write(`invites/${revokedToken}`, { groupName: "Changed" })], 403);

    const inconsistentToken = id("inconsistent-invite");
    await createInvite(inconsistentToken, groupId, {
      expiresAtEpochMs: Date.now() + 3_600_000,
      expiresAt: { seconds: Math.floor((Date.now() + 7_200_000) / 1000), nanos: 0 },
    });
    await join({
      groupId,
      inviteToken: inconsistentToken,
      user: users.bob,
      memberUids: [users.owner.uid, users.alice.uid],
      members: [member(users.owner.uid, true, "Owner"), member(users.alice.uid)],
      expected: 403,
    });

    await commit(users.alice.token, [
      { delete: documentName(`groups/${groupId}/members/${users.alice.uid}/inviteProof/current`) },
      { delete: documentName(`groups/${groupId}/members/${users.alice.uid}`) },
      write(`groups/${groupId}`, {
        memberUids: [users.owner.uid],
        members: [member(users.owner.uid, true, "Owner")],
        userCount: 1,
        rosterChangeUid: users.alice.uid,
      }),
    ]);
    await get(users.alice.token, `groups/${groupId}`, 403);
  });

  it("checks message participants, protects shared video and aligns receipt fields", async () => {
    const groupId = id("media-group");
    const inviteToken = id("media-invite");
    await createGroup(groupId, { hasActiveInvite: true });
    await createInvite(inviteToken, groupId);
    await join({
      groupId,
      inviteToken,
      user: users.alice,
      memberUids: [users.owner.uid],
      members: [member(users.owner.uid, true, "Owner")],
    });
    const messageId = id("message");
    const message = {
      creatorUid: users.owner.uid,
      groupId,
      recipientUid: users.alice.uid,
      senderSigningKey: "synthetic-signing-key",
      ciphertextStoragePath: "drive:synthetic-ciphertext",
    };
    await commit(users.owner.token, [write(`groups/${groupId}/messages/${messageId}`, message)]);
    await commit(users.owner.token, [write(`groups/${groupId}/messages/${id("message")}`, {
      ...message,
      recipientUid: users.mallory.uid,
    })], 403);
    await commit(users.owner.token, [write(`publicMessages/${id("public")}`, message)]);
    await commit(users.mallory.token, [write(`publicMessages/${id("public")}`, {
      ...message,
      creatorUid: users.mallory.uid,
    })], 403);
    await commit(users.owner.token, [write(`publicMessages/${id("public")}`, {
      ...message,
      groupId: null,
    })], 403);

    const envelopeId = `video-${"a".repeat(64)}`;
    await commit(users.owner.token, [write(`groups/${groupId}/videoEnvelopes/${envelopeId}`, {
      creatorUid: users.owner.uid,
      groupId,
      version: 1,
      videoManifest: new TextEncoder().encode("{}"),
      manifestSignature: "synthetic-signature",
      ciphertextStoragePath: "drive:synthetic-video",
      recipientUids: [users.alice.uid],
      expectedReceiptHashes: ["a".repeat(64)],
    })]);
    await commit(users.owner.token, [write(`groups/${groupId}/videoEnvelopes/video-${"b".repeat(64)}`, {
      creatorUid: users.owner.uid,
      groupId,
      videoManifest: new TextEncoder().encode("{}"),
      manifestSignature: "synthetic-signature",
      ciphertextStoragePath: "groups/another-group/videoEnvelopes/foreign.bin",
      recipientUids: [users.alice.uid],
      expectedReceiptHashes: ["a".repeat(64)],
    })], 403);
    await commit(users.owner.token, [{ delete: documentName(`groups/${groupId}/videoEnvelopes/${envelopeId}`) }], 403);
    await commit(users.alice.token, [write(`groups/${groupId}/videoReceipts/receipt-unaligned`, {
      envelopeId,
      groupId,
    })], 403);
    await commit(users.alice.token, [write(`groups/${groupId}/videoReceipts/receipt-aligned`, {
      envelopeId,
      videoReference: envelopeId,
      groupId,
    })]);
    await commit(users.alice.token, [{ delete: documentName(`groups/${groupId}/videoReceipts/receipt-aligned`) }], 403);
    await commit(users.alice.token, [write(`groups/${groupId}/videoReceipts/receipt-missing-parent`, {
      envelopeId: `video-${"b".repeat(64)}`,
      videoReference: `video-${"b".repeat(64)}`,
      groupId,
    })], 403);
  });

  it("lets a member list only their own accepted memberships across groups", async () => {
    const groupId = id("membership-query-group");
    const inviteToken = id("membership-invite");
    await createGroup(groupId, { hasActiveInvite: true });
    await createInvite(inviteToken, groupId);
    await join({
      groupId,
      inviteToken,
      user: users.alice,
      memberUids: [users.owner.uid],
      members: [member(users.owner.uid, true, "Owner")],
    });

    const names = await runQuery(users.alice.token, acceptedMembershipQuery(users.alice.uid));
    assert.ok(names.includes(documentName(`groups/${groupId}/members/${users.alice.uid}`)), JSON.stringify(names));
    await runQuery(users.mallory.token, acceptedMembershipQuery(users.alice.uid), 403);
    await runQuery(users.alice.token, { from: [{ collectionId: "members", allDescendants: true }] }, 403);
    // The rest of the refresh: the owner's groups query and the member's per-group read.
    const owned = await runQuery(users.owner.token, {
      from: [{ collectionId: "groups" }],
      where: equalityFilter("ownerUid", users.owner.uid),
    });
    assert.ok(owned.includes(documentName(`groups/${groupId}`)), JSON.stringify(owned));
    await get(users.alice.token, `groups/${groupId}`);
  });

  it("rotates an invitation atomically with a server-timed payload and rejects mixed expiry formats", async () => {
    const groupId = id("rotate-group");
    const oldToken = id("old-invite");
    const newToken = id("new-invite");
    await createGroup(groupId, { hasActiveInvite: true });
    await createInvite(oldToken, groupId);
    const invite = (token) => ({
      token,
      groupId,
      groupName: "Synthetic Group",
      ownerUid: users.owner.uid,
      shareUrl: `https://flashpaper.app/invite/${token}`,
      revoked: false,
      lifetimeMs: 86_400_000,
      createdAtEpochMs: 1,
      permission: "readWrite",
      updatedAtEpochMs: 1,
    });
    const rotation = (token, extra = {}) => [
      write(`groups/${groupId}`, { name: "Synthetic Group", hasActiveInvite: true, updatedAtEpochMs: 2 }),
      write(`invites/${token}`, { ...invite(token), ...extra }),
      serverTimestamp(`invites/${token}`, "createdAt"),
      { delete: documentName(`invites/${oldToken}`) },
    ];

    // The pre-fix client added expiresAtEpochMs next to createdAt, so the whole rotation was denied.
    await commit(users.owner.token, rotation(newToken, { expiresAtEpochMs: Date.now() + 86_400_000 }), 403);
    await get(users.alice.token, `invites/${oldToken}`);

    await commit(users.owner.token, rotation(newToken));
    await get(users.alice.token, `invites/${oldToken}`, 404);
    await join({
      groupId,
      inviteToken: oldToken,
      user: users.bob,
      memberUids: [users.owner.uid],
      members: [member(users.owner.uid, true, "Owner")],
      expected: 403,
    });
    await join({
      groupId,
      inviteToken: newToken,
      user: users.alice,
      memberUids: [users.owner.uid],
      members: [member(users.owner.uid, true, "Owner")],
    });

    // A metadata edit must not rewrite the live invitation document.
    await commit(users.owner.token, [
      write(`invites/${newToken}`, { ...invite(newToken), groupName: "Renamed" }),
      serverTimestamp(`invites/${newToken}`, "createdAt"),
    ], 403);
  });

  it("lets the owner delete a shared group without client-side member cleanup", async () => {
    const groupId = id("delete-group");
    const inviteToken = id("delete-invite");
    await createGroup(groupId, { hasActiveInvite: true });
    await createInvite(inviteToken, groupId);
    await join({
      groupId,
      inviteToken,
      user: users.alice,
      memberUids: [users.owner.uid],
      members: [member(users.owner.uid, true, "Owner")],
    });

    // Bulk member deletion without a matching roster change is denied by the member delete rule.
    await commit(users.owner.token, [
      { delete: documentName(`groups/${groupId}/members/${users.alice.uid}/inviteProof/current`) },
      { delete: documentName(`groups/${groupId}/members/${users.alice.uid}`) },
    ], 403);

    await commit(users.owner.token, [{ delete: documentName(`invites/${inviteToken}`) }]);
    await commit(users.owner.token, [{ delete: documentName(`groups/${groupId}`) }]);
  });

  it("enforces the same 120-character profile and group name ceiling", async () => {
    const longest = "a".repeat(120);
    await commit(users.owner.token, [write(`users/${users.owner.uid}`, {
      uid: users.owner.uid,
      creatorUid: users.owner.uid,
      name: longest,
    })]);
    await commit(users.owner.token, [write(`users/${users.owner.uid}`, { name: longest + "x" })], 403);
    await createGroup(id("long-group"), { name: longest + "x" }, 403);
  });
});
