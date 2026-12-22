import assert from "node:assert/strict";
import { before, describe, it } from "node:test";

const project = "demo-flashpaper";
const firestoreHost = process.env.FIRESTORE_EMULATOR_HOST;
const authHost = process.env.FIREBASE_AUTH_EMULATOR_HOST;
const storageHost = process.env.FIREBASE_STORAGE_EMULATOR_HOST;
for (const host of [firestoreHost, authHost, storageHost]) {
  assert.match(host ?? "", /^(127\.0\.0\.1|localhost):\d+$/, "Rules tests require loopback emulators");
}
const documentRoot = `http://${firestoreHost}/v1/projects/${project}/databases/(default)/documents`;
const authRoot = `http://${authHost}/identitytoolkit.googleapis.com/v1`;
const bucket = `${project}.appspot.com`;
const storageRoot = `http://${storageHost}/v0/b/${bucket}/o`;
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

// A full document replacement, like an Android `batch.set(ref, data)` without merge.
function replace(path, value) {
  return { update: { name: documentName(path), fields: fields(value) } };
}

function remove(path) {
  return { delete: documentName(path) };
}

// Seeds a legacy blob with emulator admin credentials, bypassing Storage rules.
async function seedBlob(path) {
  const response = await fetch(`${storageRoot}?name=${encodeURIComponent(path)}`, {
    method: "POST",
    headers: { Authorization: "Bearer owner", "Content-Type": "application/octet-stream" },
    body: new Uint8Array([1, 2, 3]),
  });
  assert.equal(response.status, 200, await response.text());
}

async function uploadBlob(token, path, expected) {
  const response = await fetch(`${storageRoot}?name=${encodeURIComponent(path)}`, {
    method: "POST",
    headers: { Authorization: `Firebase ${token}`, "Content-Type": "application/octet-stream" },
    body: new Uint8Array([1, 2, 3]),
  });
  assert.equal(response.status, expected, await response.text());
}

async function deleteBlob(token, path, expected) {
  const response = await fetch(`${storageRoot}/${encodeURIComponent(path)}`, {
    method: "DELETE",
    headers: { Authorization: `Firebase ${token}` },
  });
  assert.equal(response.status, expected, await response.text());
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
    id: groupId,
    creator: users.owner.uid,
    ownerUid: users.owner.uid,
    createdAtEpochMs: 1,
    name: "Synthetic Group",
    memberUids: [users.owner.uid],
    members: [member(users.owner.uid, true, "Owner")],
    userCount: 1,
    publicPermission: "readWrite",
    isReadOnly: false,
    hasActiveInvite: false,
    inviteEpoch: 0,
    ...extra,
  })], expected);
}

function deleteGroupWrites(groupId, ownerUid = users.owner.uid) {
  return [
    write(`deletedGroups/${groupId}`, { groupId, ownerUid }),
    remove(`groups/${groupId}`),
  ];
}

function revokeInviteWrite(token, updatedAtEpochMs = 2) {
  return write(`invites/${token}`, { revoked: true, updatedAtEpochMs });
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

async function join({
  groupId, inviteToken, user, memberUids, members, tokenInMember = false, driveEmail = user.email, expected = 200,
}) {
  const fields = {
    ...member(user.uid, false, user.uid),
    permission: "readWrite",
    driveEmail,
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
  const run = `${process.pid}-${Date.now()}`;
  for (const name of ["owner", "alice", "bob", "mallory"]) {
    const email = `${name}-${run}@example.invalid`;
    const response = await fetch(`${authRoot}/accounts:signUp?key=synthetic-api-key`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ email, password: "synthetic-password", returnSecureToken: true }),
    });
    const body = await response.json();
    assert.equal(response.status, 200, JSON.stringify(body));
    users[name] = { token: body.idToken, uid: body.localId, email };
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
      revokeInviteWrite(inviteToken, 2),
      write(`groups/${groupId}`, {
        memberUids: [users.owner.uid],
        members: [member(users.owner.uid, true, "Owner")],
        userCount: 1,
        rosterChangeUid: users.alice.uid,
        hasActiveInvite: false,
        inviteEpoch: 1,
      }),
    ]);
    await get(users.owner.token, `groups/${groupId}/members/${users.alice.uid}`, 404);
    // Invite deletion is permanently forbidden; tombstoned token cannot be deleted or recreated.
    await commit(users.owner.token, [remove(`invites/${inviteToken}`)], 403);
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
    await commit(users.owner.token, deleteGroupWrites(groupId));
    await join({
      groupId,
      inviteToken,
      user: users.alice,
      memberUids: [users.owner.uid],
      members: [member(users.owner.uid, true, "Owner")],
      expected: 403,
    });
    // Tombstoned deleted groupId cannot be recreated by anyone.
    await createGroup(groupId, {}, 403);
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
      shareUrl: `https://flashpaper.joeblau.com/invite/${token}`,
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
      revokeInviteWrite(oldToken, 2),
    ];

    // The pre-fix client added expiresAtEpochMs next to createdAt, so the whole rotation was denied.
    await commit(users.owner.token, rotation(newToken, { expiresAtEpochMs: Date.now() + 86_400_000 }), 403);
    await get(users.alice.token, `invites/${oldToken}`);

    await commit(users.owner.token, rotation(newToken));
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

    await commit(users.owner.token, [revokeInviteWrite(inviteToken, 2)]);
    await commit(users.owner.token, [remove(`groups/${groupId}`)], 403);
    await commit(users.owner.token, deleteGroupWrites(groupId));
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
  it("accepts the Android invite issue, metadata edit, join and owned-group deletion batches", async () => {
    const groupId = id("android-group");
    const inviteToken = id("android-invite");
    const owner = member(users.owner.uid, true, "Owner");
    await createGroup(groupId, { ownerDriveEmail: users.owner.email });
    // GroupFirestoreWrites.issueInvite: group metadata plus an invitation stamped only by the server clock.
    const androidInvite = {
      token: inviteToken,
      groupId,
      groupName: "Synthetic Group",
      ownerUid: users.owner.uid,
      shareUrl: `https://flashpaper.joeblau.com/invite/${inviteToken}`,
      revoked: false,
      lifetimeMs: 86_400_000,
      permission: "readWrite",
      updatedAtEpochMs: 5,
    };
    // A device-clock expiry next to the server issue time matches neither create branch and fails the batch.
    await commit(users.owner.token, [
      write(`groups/${groupId}`, { hasActiveInvite: true, updatedAtEpochMs: 4 }),
      replace(`invites/${inviteToken}`, { ...androidInvite, expiresAtEpochMs: Date.now() + 86_400_000 }),
      serverTimestamp(`invites/${inviteToken}`, "createdAt"),
    ], 403);
    await commit(users.owner.token, [
      write(`groups/${groupId}`, { hasActiveInvite: true, updatedAtEpochMs: 5 }),
      replace(`invites/${inviteToken}`, androidInvite),
      serverTimestamp(`invites/${inviteToken}`, "createdAt"),
    ]);

    // GroupFirestoreWrites.metadataEdit writes only the group. Re-issuing the live invite in the same
    // batch would be rejected and take the rename down with it.
    await commit(users.owner.token, [
      write(`groups/${groupId}`, { name: "Renamed", updatedAtEpochMs: 6 }),
      replace(`invites/${inviteToken}`, androidInvite),
      serverTimestamp(`invites/${inviteToken}`, "createdAt"),
    ], 403);
    await commit(users.owner.token, [write(`groups/${groupId}`, { name: "Renamed", updatedAtEpochMs: 6 })]);

    // GroupFirestoreWrites.join: the server-clock invitation admits the member; no token in the member row.
    await join({ groupId, inviteToken, user: users.alice, memberUids: [users.owner.uid], members: [owner] });

    // The client-side cascade deleted joined member rows without a roster update and was denied.
    await commit(users.owner.token, [
      remove(`groups/${groupId}/members/${users.alice.uid}/inviteProof/current`),
      remove(`groups/${groupId}/members/${users.alice.uid}`),
    ], 403);
    // A stale invite token would fail the batch, so the client includes only a live invite it owns.
    await commit(users.owner.token, [revokeInviteWrite(id("stale-invite"), 7), ...deleteGroupWrites(groupId)], 403);
    // GroupFirestoreWrites.ownedGroupDeletion: tombstone invite, write deletedGroups tombstone, and delete group.
    await commit(users.owner.token, [revokeInviteWrite(inviteToken, 7), ...deleteGroupWrites(groupId)]);
  });

  it("lets the owner find and delete a group after removing its last joined member", async () => {
    const groupId = id("emptied-group");
    const inviteToken = id("emptied-invite");
    const owner = member(users.owner.uid, true, "Owner");
    await createGroup(groupId, { hasActiveInvite: true });
    await createInvite(inviteToken, groupId);
    await join({ groupId, inviteToken, user: users.alice, memberUids: [users.owner.uid], members: [owner] });
    // removeSharedMembership: the member, its proof, the tombstoned invite, inviteEpoch bump and the roster in one write.
    await commit(users.owner.token, [
      remove(`groups/${groupId}/members/${users.alice.uid}/inviteProof/current`),
      remove(`groups/${groupId}/members/${users.alice.uid}`),
      revokeInviteWrite(inviteToken, 2),
      write(`groups/${groupId}`, {
        memberUids: [users.owner.uid],
        members: [owner],
        userCount: 1,
        rosterChangeUid: users.alice.uid,
        hasActiveInvite: false,
        inviteEpoch: 1,
      }),
    ]);
    // The local copy now has no share link and no joined member, but groups/{id} is still on the server.
    // deleteGroup must look it up and delete it so onGroupDeleted removes the member's earlier content.
    await get(users.owner.token, `groups/${groupId}`);
    await commit(users.owner.token, deleteGroupWrites(groupId));
    // A missing group reads as denied, not as not-found, so a never-published group's lookup fails
    // with PERMISSION_DENIED and deleteGroup treats that as nothing on the server to clean up.
    await get(users.owner.token, `groups/${groupId}`, 403);
    await get(users.owner.token, `groups/${id("never-published")}`, 403);
  });

  it("binds delivery addresses to each participant's own signed-in account", async () => {
    const groupId = id("address-group");
    const inviteToken = id("address-invite");
    const owner = member(users.owner.uid, true, "Owner");
    await createGroup(groupId, { ownerDriveEmail: users.alice.email }, 403);
    await createGroup(groupId, { hasActiveInvite: true, ownerDriveEmail: users.owner.email });
    await commit(users.owner.token, [write(`groups/${groupId}`, { ownerDriveEmail: users.mallory.email })], 403);
    await createInvite(inviteToken, groupId);

    await join({
      groupId, inviteToken, user: users.alice, memberUids: [users.owner.uid], members: [owner],
      driveEmail: users.mallory.email, expected: 403,
    });
    await join({ groupId, inviteToken, user: users.alice, memberUids: [users.owner.uid], members: [owner] });

    const aliceRow = `groups/${groupId}/members/${users.alice.uid}`;
    await commit(users.alice.token, [write(aliceRow, { driveEmail: users.mallory.email })], 403);
    await commit(users.owner.token, [write(aliceRow, { driveEmail: users.owner.email })], 403);
    await commit(users.owner.token, [write(aliceRow, { displayName: "Alice A" })]);
    await commit(users.alice.token, [write(aliceRow, { driveEmail: users.alice.email, updatedAtEpochMs: 3 })]);

    const profile = { uid: users.alice.uid, creatorUid: users.alice.uid, name: "Alice" };
    await commit(users.alice.token, [write(`users/${users.alice.uid}`, { ...profile, email: users.mallory.email })], 403);
    await commit(users.alice.token, [write(`users/${users.alice.uid}`, { ...profile, email: users.alice.email })]);
  });

  it("applies the same message and video delete permissions to records and legacy Storage blobs", async () => {
    const groupId = id("blob-group");
    const inviteToken = id("blob-invite");
    const owner = member(users.owner.uid, true, "Owner");
    await createGroup(groupId, { hasActiveInvite: true });
    await createInvite(inviteToken, groupId);
    await join({ groupId, inviteToken, user: users.alice, memberUids: [users.owner.uid], members: [owner] });
    await join({
      groupId,
      inviteToken,
      user: users.bob,
      memberUids: [users.owner.uid, users.alice.uid],
      members: [owner, member(users.alice.uid)],
    });

    const cases = [
      // Movies: only the recipient, never the creator or the owner.
      { messageId: id("movie"), creator: users.alice, recipient: users.bob,
        denied: [users.alice, users.owner, users.mallory], allowed: users.bob },
      // Other media: the owner may delete another member's message.
      { messageId: id("photo"), creator: users.alice, recipient: users.bob,
        denied: [users.mallory], allowed: users.owner },
      // Other media: the creator may delete its own message.
      { messageId: id("photo"), creator: users.alice, recipient: users.bob, denied: [], allowed: users.alice },
      // Other media: the recipient may delete; an unrelated member may not.
      { messageId: id("photo"), creator: users.owner, recipient: users.alice,
        denied: [users.bob, users.mallory], allowed: users.alice },
    ];
    for (const { messageId, creator, recipient, denied, allowed } of cases) {
      const recordPath = `groups/${groupId}/messages/${messageId}`;
      const blobPath = `${recordPath}/ciphertext.dat`;
      await commit(creator.token, [write(recordPath, {
        creatorUid: creator.uid,
        groupId,
        recipientUid: recipient.uid,
        senderSigningKey: "synthetic-signing-key",
        ciphertextStoragePath: blobPath,
      })]);
      await seedBlob(blobPath);
      await uploadBlob(creator.token, `${recordPath}/replacement.dat`, 403);
      for (const user of denied) {
        await deleteBlob(user.token, blobPath, 403);
        await commit(user.token, [remove(recordPath)], 403);
      }
      await deleteBlob(allowed.token, blobPath, 204);
      await commit(allowed.token, [remove(recordPath)]);
    }

    // A blob without its record belongs to the owner's cleanup.
    const orphan = `groups/${groupId}/messages/${id("orphan")}/ciphertext.dat`;
    await seedBlob(orphan);
    await deleteBlob(users.alice.token, orphan, 403);
    await deleteBlob(users.owner.token, orphan, 204);

    // Shared video ciphertext is removed only by trusted receipt lifecycle code, as in Firestore.
    const envelopeId = `video-${"c".repeat(64)}`;
    for (const blobPath of [
      `groups/${groupId}/videoEnvelopes/${envelopeId}.bin`,
      `groups/${groupId}/video-envelopes/${envelopeId}/asset.bin`,
    ]) {
      await seedBlob(blobPath);
      for (const user of [users.owner, users.alice, users.bob]) await deleteBlob(user.token, blobPath, 403);
      await uploadBlob(users.owner.token, `${blobPath}.copy`, 403);
    }
  });

  it("allows owners to publish and delete per-device public key documents", async () => {
    const hash = "583f519609c5b46d320eeb62b8f6d2303e23db27c09b5bf8be106078901ab202";
    const canonicalPath = `publicKeys/flashpaper-public-key-${users.alice.uid}`;
    const devicePath = `publicKeys/flashpaper-public-key-${users.alice.uid}-${hash}`;
    const badSuffixPath = `publicKeys/flashpaper-public-key-${users.alice.uid}-${"Z".repeat(64)}`;
    const payload = {
      ownerUid: users.alice.uid,
      creator: users.alice.uid,
      encryption: new Uint8Array(32).fill(1),
      signing: new Uint8Array(32).fill(2),
      videoEnvelopeVersion: 2,
      cryptoVersion: 2,
      updatedAtEpochMs: 1,
    };

    await commit(users.alice.token, [write(canonicalPath, payload)]);
    await commit(users.alice.token, [write(devicePath, payload)]);
    await commit(users.alice.token, [write(badSuffixPath, payload)], 403);
    await commit(users.bob.token, [write(devicePath, { ...payload, ownerUid: users.bob.uid, creator: users.bob.uid })], 403);
    await commit(users.bob.token, [remove(devicePath)], 403);
    await commit(users.alice.token, [remove(devicePath)]);
    await commit(users.alice.token, [remove(canonicalPath)]);
  });

  it("blocks reserved groupId public, creator spoofing on publicKeys, post-leave phantom member joins, read-only write bypasses, mismatched message fields, and allows recipientRecordName publicMessages queries", async () => {
    // F023: reserved groupId "public" cannot be created.
    await createGroup("public", {}, 403);

    // F001 + F038: publicKeys rejects mismatched creator/creatorUid, missing ownerUid, and mistyped optional fields.
    const spoofPath = `publicKeys/flashpaper-public-key-${users.mallory.uid}`;
    const validKey = {
      ownerUid: users.mallory.uid,
      creator: users.mallory.uid,
      encryption: new Uint8Array(32).fill(3),
      signing: new Uint8Array(32).fill(4),
      videoEnvelopeVersion: 2,
    };
    await commit(users.mallory.token, [write(spoofPath, { ...validKey, creatorUid: users.mallory.uid, creator: users.alice.uid })], 403);
    await commit(users.mallory.token, [write(spoofPath, { ...validKey, previousSigning: "not-bytes" })], 403);

    // F013 + F025 + F034 + F098 + F118 + F188: group invite epoch, phantom member creation, read-only enforcement, and publicMessages queries.
    const groupId = id("hardened-group");
    const inviteToken = id("hardened-invite");
    const owner = member(users.owner.uid, true, "Owner");
    await createGroup(groupId, { hasActiveInvite: true });
    await createInvite(inviteToken, groupId);
    await join({ groupId, inviteToken, user: users.alice, memberUids: [users.owner.uid], members: [owner] });

    // F034 + F098: arbitrary storage path or conflicting recipientUid/recipientRecordName rejected.
    await commit(users.owner.token, [write(`groups/${groupId}/messages/${id("bad-path")}`, {
      creatorUid: users.owner.uid,
      groupId,
      recipientUid: users.alice.uid,
      senderSigningKey: "synthetic-signing-key",
      ciphertextStoragePath: "groups/other/messages/m/ciphertext.dat",
    })], 403);
    await commit(users.owner.token, [write(`groups/${groupId}/messages/${id("bad-recip")}`, {
      creatorUid: users.owner.uid,
      groupId,
      recipientUid: users.alice.uid,
      recipientRecordName: users.owner.uid,
      senderSigningKey: "synthetic-signing-key",
      ciphertextStoragePath: "drive:valid-id",
    })], 403);

    // F118: publicMessages allows recipientRecordName, recipientUid, and creatorUid queries.
    const pubId = id("pub-query");
    await commit(users.owner.token, [write(`publicMessages/${pubId}`, {
      creatorUid: users.owner.uid,
      groupId,
      recipientUid: users.alice.uid,
      recipientRecordName: users.alice.uid,
      senderSigningKey: "synthetic-signing-key",
      ciphertextStoragePath: "drive:valid-public",
    })]);
    for (const [token, fieldPath, uid] of [
      [users.alice.token, "recipientRecordName", users.alice.uid],
      [users.alice.token, "recipientUid", users.alice.uid],
      [users.owner.token, "creatorUid", users.owner.uid],
    ]) {
      const found = await runQuery(token, {
        from: [{ collectionId: "publicMessages" }],
        where: equalityFilter(fieldPath, uid),
      });
      assert.ok(found.includes(documentName(`publicMessages/${pubId}`)), `${fieldPath} query failed`);
    }

    // F188: setting per-member permission to readOnly blocks writes even when group is readWrite.
    await commit(users.owner.token, [write(`groups/${groupId}/members/${users.alice.uid}`, { permission: "readOnly" })]);
    await commit(users.alice.token, [write(`groups/${groupId}/messages/${id("ro-denied")}`, {
      creatorUid: users.alice.uid,
      groupId,
      recipientUid: users.owner.uid,
      senderSigningKey: "synthetic-signing-key",
      ciphertextStoragePath: "drive:should-fail",
    })], 403);

    // F025: Alice leaves, leaving rosterChangeUid == alice; a 2-doc phantom member create without updating group fails.
    await commit(users.alice.token, [
      remove(`groups/${groupId}/members/${users.alice.uid}/inviteProof/current`),
      remove(`groups/${groupId}/members/${users.alice.uid}`),
      write(`groups/${groupId}`, {
        memberUids: [users.owner.uid],
        members: [owner],
        userCount: 1,
        rosterChangeUid: users.alice.uid,
      }),
    ]);
    await commit(users.alice.token, [
      write(`groups/${groupId}/members/${users.alice.uid}`, { ...member(users.alice.uid), permission: "readOnly" }),
      write(`groups/${groupId}/members/${users.alice.uid}/inviteProof/current`, { inviteToken }),
    ], 403);

    // F013: Bob joins, then owner removes Bob WITHOUT deleting inviteToken -> inviteEpoch increment blocks replay!
    await join({ groupId, inviteToken, user: users.bob, memberUids: [users.owner.uid], members: [owner] });
    await commit(users.owner.token, [
      remove(`groups/${groupId}/members/${users.bob.uid}/inviteProof/current`),
      remove(`groups/${groupId}/members/${users.bob.uid}`),
      write(`groups/${groupId}`, {
        memberUids: [users.owner.uid],
        members: [owner],
        userCount: 1,
        rosterChangeUid: users.bob.uid,
        hasActiveInvite: false,
        inviteEpoch: 1,
      }),
    ]);
    await join({
      groupId,
      inviteToken,
      user: users.bob,
      memberUids: [users.owner.uid],
      members: [owner],
      expected: 403,
    });
  });
});
