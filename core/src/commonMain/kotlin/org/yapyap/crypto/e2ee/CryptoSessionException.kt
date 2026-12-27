package org.yapyap.crypto.e2ee

import org.yapyap.protocol.PeerId

/**
 * Runtime failures that can occur while handling live crypto sessions (peer traffic, timing,
 * store state). Programming mistakes and invalid local API use should throw [IllegalArgumentException]
 * via [require] or [error] instead.
 */
internal sealed class CryptoSessionException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {

    /** We hold no session of the generation the frame names. */
    class NoSession(peerDeviceId: PeerId, sessionGeneration: Int) :
        CryptoSessionException("No crypto session for peer=$peerDeviceId (generation=$sessionGeneration)")

    /**
     * We hold sessions of the frame's generation, but none of them opens it: the peer's ratchet and ours disagree, or
     * the key was used or dropped before. [reasons] says why, per session tried.
     */
    class SessionCannotOpen(
        peerDeviceId: PeerId,
        sessionGeneration: Int,
        messageNumber: Int,
        reasons: List<String>,
        cause: Throwable?,
    ) : CryptoSessionException(
        "No stored session opens the frame of peer=$peerDeviceId (generation=$sessionGeneration, " +
                "messageNumber=$messageNumber): ${reasons.joinToString("; ")}",
        cause,
    )

    class HandshakeRequired(peerDeviceId: PeerId) :
        CryptoSessionException("Handshake required for peer=$peerDeviceId")

    class HandshakeMismatch(detail: String) :
        CryptoSessionException("Handshake mismatch: $detail")

    /** The handshake names a signed prekey of ours that we do not hold (deleted after its grace period, or never ours). */
    class UnknownSignedPreKey(signedPreKeyId: String) :
        CryptoSessionException("Unknown local signed prekey id=$signedPreKeyId")

    /** A 4-DH handshake names a one-time prekey we do not hold reserved for its sender. */
    class UnknownOneTimePreKey(oneTimePreKeyId: String) :
        CryptoSessionException("Unknown or not reserved one-time prekey id=$oneTimePreKeyId")

    class MissingInitiatorEphemeral(peerDeviceId: PeerId) :
        CryptoSessionException("Missing initiator ephemeral key for peer=$peerDeviceId")

    class MessageSkipExceeded(recvMessageNumber: Int, until: Int) :
        CryptoSessionException(
            "Too many skipped messages: current=$recvMessageNumber, until=$until",
        )

    class SupersededDhChain(messageNumber: Int) :
        CryptoSessionException(
            "No skipped message key for superseded DH chain (messageNumber=$messageNumber)",
        )

    class Replay(messageNumber: Int) :
        CryptoSessionException("Ratchet message replay (messageNumber=$messageNumber)")

    /** AEAD or other crypto primitive failure while opening a ratchet message (often wrong session row). */
    class DecryptionFailed(cause: Throwable) :
        CryptoSessionException(
            message = "Ratchet decryption failed: ${cause.message ?: cause::class.simpleName.orEmpty()}",
            cause = cause,
        )

    /**
     * Peer-sent wire frame exceeds the configured capacity limits (transport capacity / DoS guard).
     * Thrown by the decode path; the encode path uses [IllegalArgumentException] via [require] for
     * the same violation because that is a programming error, not hostile input.
     */
    class OversizedFrame(detail: String) :
        CryptoSessionException("Frame exceeds configured limit: $detail")
}
