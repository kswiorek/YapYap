## Data Types

Typed keys, ids, entities and time values — never raw bytes, strings or bare millisecond numbers. This file derives
from docs/guide.md §4 (Data types — the authoritative rules-of-the-code document), corroborated by the core's own type
definitions and owner decisions.

### Keys, ids and entities are typed

Public keys (`SigningPublicKey`, `EncryptionPublicKey` under `PublicKey` in protocol/identity) and private keys
(`SigningPrivateKey`, `EncryptionPrivateKey` under `PrivateKey` in crypto/keys) are separate hierarchies so a private
key can never stand where a wire key is expected. Key types wrap the bytes, compare by content, and never print a
private key. Identifiers are never raw strings or UUIDs in signatures: `PeerId`/`AccountId` are dedicated data classes
enforcing invariants with `require()` in init; `RoomId`, `MessageId` and `SyncId` are `@JvmInline` value classes over
`Uuid`; prekey ids
(`SignedPreKeyId`, `OneTimePreKeyId`) and file ids (`FileId`, `TransferId`, `SealKey` — exactly 32 bytes, never printed)
follow the same pattern. Validation is fail-fast at construction/decode points, never deferred. Raw `ByteArray` keys
appear only at the wire (codecs, payload classes) and inside the ratchet — convert at that boundary.

```kotlin
public data class PeerId(val id: String) {
    init { require(id.isNotBlank()) { "PeerId cannot be blank" } }
}

@JvmInline public value class RoomId(public val value: Uuid) {
    public companion object { public val GLOBAL: RoomId = RoomId(Uuid.NIL) }
}
```

Source: guide.md §4.

### Secrets and capabilities are never printed

A value that lets its holder do something is never printed. That covers private keys, seal keys and onboarding
secrets. It also covers capabilities that are not keys: with an FCM registration token, or a WebPush endpoint and
its `auth` secret, anyone can push to the device. A type holding such a value overrides `toString` to say what it is
without the value: `SealKey(redacted)`, the token's length, the gateway device it names. A data class holding one
overrides it too, because the generated `toString` prints every property. The value never goes into a log field or
an exception message either. Public keys and ids may be printed (a public key as a short hex prefix).

```kotlin
data class Fcm(val projectId: String, val token: String) : PushTarget {
    override fun toString(): String = "Fcm(projectId=$projectId, token of ${token.length} chars)"
}
```

Source: owner decision, 2026-12-19.

### Time values are typed

A point in time is `kotlin.time.Instant` and a span is `kotlin.time.Duration`, in fields, parameters, constants and
return types — never a bare `Long`/`Int` of milliseconds or seconds. Bare numbers appear only where the value goes on
the
wire (protocol codecs, envelope fields) and at storage columns; convert at that edge, as with raw key bytes. A `Long`
named `…Ms`, `…Millis` or `…AtMillis` is the smell.

```kotlin
// Yes
val GROUP_WINDOW: Duration = 5.minutes
suspend fun unread(roomId: RoomId, read: ReadPosition, readBefore: Instant?): List<StoredMessage>

// No
const val GROUP_WINDOW_MS: Long = 5 * 60 * 1000L
suspend fun unread(roomId: RoomId, read: ReadPosition, readBeforeMillis: Long): List<StoredMessage>
```

Source: owner decision, 2026-12-05.

### Keyring entries are KeySlots with stable names

Each key the app holds outside the database has one `KeySlot` in the OS keyring; a slot's keyring name never changes for
an existing slot.

Source: guide.md §4.

### One entity per table, named for what it is

Stored entities are named for what they are, with no `Row`/`Record` suffixes. A stored entity contains its identity
rather than duplicating it: `Account` (with its `AccountDevice`s, in orchestrator/identity) is the stored account;
`AccountIdentity`/`DeviceIdentity` are what an account or device presents about itself (carried in bootstrap payloads).
Public and private halves are separate types: `SignedPreKey` is what peers see; `LocalSignedPreKey` adds our private
half.

Source: guide.md §4.

### Generated SQLDelight classes never leave their store

Generated SQLDelight row classes never leave their store; column adapters map columns straight to the owning layer's
domain types where they can. Column-mapped types live with the layer that owns their tables (`OpkStatus` in
crypto/store, `VerificationState` in orchestrator/dag); the schema may name them, hand-written persistence code does
not.

Source: guide.md §2, §4.
