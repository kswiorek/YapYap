package org.yapyap.crypto.identity

import org.yapyap.crypto.keys.EncryptionPrivateKey
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.OneTimePreKeyId
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.protocol.identity.SignedPreKeyId
import kotlin.time.Instant

/** Our own signed prekey, with the private half from the keystore. */
internal data class LocalSignedPreKey(
    val preKey: SignedPreKey,
    val privateKey: EncryptionPrivateKey,
) {
    val id: SignedPreKeyId get() = preKey.id
    val publicKey: EncryptionPublicKey get() = preKey.publicKey
}

/**
 * Lifecycle of a stored signed prekey (docs/modules/e2ee.md "SPK rotation"). Only this device's own rows
 * move through all three; a peer's row is only ever [ACTIVE] (replaced when the peer rotates).
 */
public enum class SignedPreKeyStatus {
    /** Created locally, its `SetSignedPreKey` not yet committed by the fold. */
    PENDING,

    /** The device's current prekey on the chain. */
    ACTIVE,

    /** Superseded on the chain; kept for the grace period so late handshakes still open. */
    RETIRED,
}

/** One of this device's signed prekeys as stored, with its rotation timestamps. */
internal data class StoredSignedPreKey(
    val preKey: SignedPreKey,
    val status: SignedPreKeyStatus,
    val createdAt: Instant,
    val activatedAt: Instant?,
    val retiredAt: Instant?,
    val publishedAt: Instant?,
)

/** One-time prekey reserved locally for one peer device's next 4-DH handshake. */
internal data class LocalOneTimePreKey(
    val id: OneTimePreKeyId,
    val publicKey: EncryptionPublicKey,
    val privateKey: EncryptionPrivateKey,
)

/** A peer's keys needed to start an X3DH handshake with it; the prekey signature is already verified. */
internal data class PeerPreKeyBundle(
    val identityKey: EncryptionPublicKey,
    val signedPreKey: SignedPreKey,
)
