# Group rooms

A room lets every phone in a group reach every other phone directly. A person who opens an invite link can send to
the whole group and hear from it at once, even while the owner's phone is off. The owner sends the link, the new
person joins, and nobody does anything else.

Before rooms, the owner's phone confirmed each join and forwarded everything between the other members. That path
still exists for members whose app has no room support.

## Who does what

- The **relay** ([`peerRoom`](../cloud/functions/src/peerRoom.ts)) stores one sealed card for each phone and one sealed
  key for each invitation. It cannot open either. Room, card and invitation IDs are stored only as SHA-256 hashes.
- The **owner's phone** opens the room, issues invitations, and replaces the key when somebody leaves or is removed.
- **Every phone** reads the room before it sends, then sends straight to each card.

The relay learns that a room exists, how many cards it holds, and when they change. It does not learn names, titles,
keys, group IDs or who a card belongs to.

## Derived values

`HKDF(secret, salt, info)` is HKDF-SHA256 with a 32-byte result. Every `info` starts with `Flashpaper/room/v1/`.
`scope` is the 16 group UUID bytes followed by the owner's 32-byte public key. `epoch` is a big-endian `UInt32`.
IDs, routes and credentials travel as unpadded base64url.

| Value | Secret | Salt | Info |
|---|---|---|---|
| Room ID, admin credential | owner's private key | `scope` | `room`, `admin` |
| Card ID, card credential | phone's private key | `scope` | `card`, `card owner` |
| Room key | owner's private key | `scope` + `epoch` | `key` |
| Standing secret | owner's private key | `scope` + `epoch` | `standing` |
| Inbox route, inbox credential | phone's private key | `scope` + `epoch` | `inbox`, `inbox owner` |
| Owner's own grant key | owner's private key | `scope` | `self` |
| Invitation ID, invitation grant key | link bytes or standing secret | empty | `invite`, `grant` |
| iCloud tag (first 16 bytes) | UTF-8 user record name | room ID bytes | `icloud` |

Phones store the values they derived. After a key rotation they keep using the stored room, card and credentials and
publish the new public key on the same card.

## Sealed values

All boxes are ChaCha20-Poly1305 in combined form (12-byte nonce, ciphertext, 16-byte tag). Integers are big-endian.

| Value | Plaintext | Key | Authenticated data |
|---|---|---|---|
| Grant | `FPR1`, room ID (32), epoch (4), room key (32) | invitation grant key, or `self` | `Flashpaper/room/v1/grant` |
| Card | `FPC1`, epoch (4), flags (1), public key (32), inbox route (32), generation (8), iCloud tag (16), name length (1), UTF-8 name (at most 64) | room key of that epoch | `Flashpaper/room/v1/card` + card ID bytes |
| Envelope | sender's public key (32), pairwise box bytes | room key of the recipient card's epoch | `Flashpaper/room/v1/envelope` + inbox route bytes |

Card flags: `1` owner, `2` iCloud member. A card without an iCloud tag holds 16 zero bytes. After a key change the
owner sends each remaining member's grant through the ordinary pairwise channel instead of an invitation grant key.

The room key is not known yet when a phone asks to join, so the card in a join request is sealed with the invitation
grant key and carries epoch `0` and 32 zero bytes as its inbox route. Only the owner can open it, which is enough to
include the phone in a key change. The phone replaces it with its real card as soon as its inbox is registered. Other
phones skip cards that they cannot open, and nobody sends to a zero inbox route.

An envelope is delivered with `peerPush` to the recipient's inbox route. The pairwise box inside is the same box the
two phones would otherwise exchange on their pairwise route, so the sender is authenticated by its own key.

Two packets travel inside pairwise boxes, always silently:

- `FPO1` (offer): group (16), generation (8), standing secret (32), packet ID (16), sent milliseconds (8). The owner
  sends it on the pairwise route to a member that has no card yet. Older apps ignore it.
- `FPH1` (look again): kind (1: `1` joined, `2` changed), group (16), packet ID (16), sent milliseconds (8).

iCloud members receive `FPS1`, standing secret (32) and owner public key (32) in the encrypted `room` field of the
CloudKit `Group` record.

## Edges between members

A member keeps one stored membership, to the owner. Edges to other members come from the cards and are never stored as
memberships, so they create no camera tile. They use generation `1` and `toOwner = false` in `FPD1` and `FPD2`.
Profiles, rosters and pictures still come from the owner.

## Rules

1. **Join.** Ask the room first. If it refuses or cannot be reached, use the older request to the link's push route
   and keep retrying the room while the join is pending. On success the membership is confirmed at once: register the
   inbox, write the card, send `FPG1` join to the owner and `FPH1` joined to the others.
2. **Send.** Read the room, waiting at most a few seconds, then send to the owner's membership and every other card.
   If the room cannot be read, use the cards from last time, and send to anybody who was missing once it can be read.
3. **Receive.** If an envelope comes from an unknown key, read the room. Drop it if the key is still unknown, and keep
   it for later if the room could not be read.
   After a key rotation the sender keeps using its old key until it receives `FPK2`. Until then a phone that already
   moved the membership treats the old key as the new one.
   An envelope to a phone's new key does not end that phone's own key rotation, because its sender may know the key only
   from the card. Only `FPK2` or a packet on the pairwise route does.
4. **Forward.** The owner's phone forwards between two members only when one of them has no card. It reads the room
   before it decides, and offers no room to a member whose flash it still has to forward.
5. **Remove.** The owner drops the card and replaces the key in one request. `410` tells a phone it was removed.
   `404` means that the room is gone, and the phone falls back to the owner's phone until a new offer arrives. The same
   goes for `410` when a phone has not read the room for 59 days, because the relay forgets a room after 60. The owner
   opens such a room again with a key and a standing secret that nobody has seen.
6. **One link, one phone.** Joining through the room deletes the link's push route, and redeeming the push route
   revokes the room invitation. The owner's phone forgets a link as soon as it finds the card that used it, and does
   not register the push routes of its links again before it has read the room.
7. **Forged edges.** From a key that is not the owner's, a member accepts only `FPD1`, `FPD2`, `FPH1` and an `FPG1`
   group tap. Group taps go to phone members only, not to iCloud members.
8. **No room service.** Every room request may fail without breaking invite links, sending or receiving.
