package org.yapyap.crypto.e2ee.session

import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.OneTimePreKeyId
import kotlin.time.Instant

/**
 * Protocol-invariant wire-format constraints for crypto session payloads. These are fixed by the
 * cryptographic algorithms and wire format, not by transport capacity — they never change at runtime.
 *
 * Capacity limits (max frame/body/plaintext/control bytes) that depend on transport limits live in
 * [CryptoLimits] and are enforced by [CryptoWireCodec].
 */
internal object CryptoWireLimits {
    /** X25519 keys are stored in DER form in this stack (~44 bytes); cap prevents hostile oversize. */
    const val MAX_DH_PUBLIC_KEY_BYTES: Int = 64
    const val MAX_X3DH_EPHEMERAL_KEY_BYTES: Int = 64
    const val MAX_STRING_ID_BYTES: Int = 256
    const val MAX_OPK_ID_BYTES: Int = 64
    const val MAX_OPK_PUBLIC_KEY_BYTES: Int = 64

    /** Most message keys one receive chain may skip ahead at once; a larger gap is refused. */
    const val MAX_SKIP_PER_CHAIN_STEP: Int = 256

    /**
     * Most skipped-key entries (message keys and superseded-chain markers) a session holds; beyond
     * it the oldest are dropped. One message can skip twice (the end of the previous chain and the
     * start of its own) and add one marker, so it never pushes out a key it has just derived.
     */
    const val MAX_SKIPPED_KEYS_COUNT: Int = 2 * MAX_SKIP_PER_CHAIN_STEP + 1

    fun requireDhPublicKeySize(size: Int) {
        require(size in 1..MAX_DH_PUBLIC_KEY_BYTES) {
            "DH public key size $size exceeds max $MAX_DH_PUBLIC_KEY_BYTES"
        }
    }

    fun requireX3dhEphemeralKeySize(size: Int) {
        require(size in 1..MAX_X3DH_EPHEMERAL_KEY_BYTES) {
            "X3DH ephemeral key size $size exceeds max $MAX_X3DH_EPHEMERAL_KEY_BYTES"
        }
    }

    fun requireOpkIdSize(size: Int) {
        require(size in 1..MAX_OPK_ID_BYTES) { "OPK id size $size exceeds max $MAX_OPK_ID_BYTES" }
    }

    fun requireOpkPublicKeySize(size: Int) {
        require(size in 1..MAX_OPK_PUBLIC_KEY_BYTES) {
            "OPK public key size $size exceeds max $MAX_OPK_PUBLIC_KEY_BYTES"
        }
    }

    fun requireStringIdSize(size: Int) {
        require(size in 0..MAX_STRING_ID_BYTES) {
            "string id size $size exceeds max $MAX_STRING_ID_BYTES"
        }
    }
}

internal data class SessionWireFrame(
    val sessionGeneration: Int = 1,
    /** The X3DH handshake, attached by the initiator until the peer has replied on this generation. */
    val outerHandshake: X3dhWireInfo?,
    val ratchet: RatchetCiphertext,
) {
    companion object {
        /**
         * Max header bytes added by the wire codec around the ratchet ciphertext (worst case: a
         * first-flight message with the X3DH handshake attached).
         * MAGIC(4) + VERSION(1) + generation(4) + hasOuter(1)
         * + outer length prefix(4) + outer content + ratchet length prefix(4).
         * Outer content worst case (using protocol caps): ephKey(4+64) + spkId(4+256)
         * + generation(4) + mode(1) + opkFlag(1) + opkId(4+256) = 594, giving 10 + 4 + 594 + 4 = 612.
         */
        const val MAX_HEADER_BYTES: Int = 612
    }
}

internal sealed interface RatchetInnerPlaintext {
    val bytes: ByteArray

    /**
     * Application bytes alone. Every message we send carries an offer; this is what a received
     * message decodes to when its offer is unusable (and the bare encoding stays readable).
     */
    data class Payload(override val bytes: ByteArray) : RatchetInnerPlaintext

    /** Application bytes plus the sender's one-time prekey reserved for our next handshake to it. */
    data class WithOpkOffer(
        override val bytes: ByteArray,
        val offer: OpkOffer,
    ) : RatchetInnerPlaintext

    companion object {
        /**
         * Bytes added by the wire codec around the application plaintext, worst case (an OPK offer
         * attached): kind(1) + length prefix(4) + opkId(4 + 64) + opkPublicKey(4 + 64).
         */
        const val ENCODED_OVERHEAD: Int = 141
    }
}

/**
 * A one-time prekey the sender reserved for the receiving device (docs/modules/e2ee.md "One-time
 * prekeys"): the receiver uses it for its next session bootstrap to the sender (4-DH). It arrives
 * inside an authenticated ratchet message, so it carries no signature; the receiver only checks
 * that [id] derives from [publicKey].
 */
internal data class OpkOffer(
    val id: OneTimePreKeyId,
    val publicKey: EncryptionPublicKey,
)

internal data class CryptoSessionRecord(
    val peerDeviceId: PeerId,
    val ratchetState: RatchetSessionState,
    val meta: CryptoSessionMeta,
    val canonical: Boolean,
)

internal data class CryptoSessionMeta(
    val role: SessionRole,
    val x3dhMode: X3dhMode,
    val handshakeSpkId: String,
    val handshakeOpkId: String? = null,
    val initiatorEphemeralPrivateKey: ByteArray? = null,
    val initiatorEphemeralPublicKey: ByteArray? = null,
    val status: SessionStatus = SessionStatus.ACTIVE,
    val sessionGeneration: Int = 1,
    val createdAt: Instant,
    val updatedAt: Instant,
)

public enum class SessionRole { INITIATOR, RESPONDER }
public enum class SessionStatus { ACTIVE, SUPERSEDED }
