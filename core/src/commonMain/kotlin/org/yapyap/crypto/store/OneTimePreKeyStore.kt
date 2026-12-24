package org.yapyap.crypto.store

import org.yapyap.crypto.e2ee.session.OpkOffer
import org.yapyap.crypto.identity.LocalOneTimePreKey
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.OneTimePreKeyId

/** Lifecycle of one of this device's one-time prekeys. */
public enum class OpkStatus {
    /** Reserved for one peer device's next 4-DH handshake to us; offered on every message to it. */
    RESERVED,

    /** Used by a bootstrap; its keyring entry and row are deleted right after (or by maintenance). */
    CONSUMED,
}

/**
 * This device's one-time prekeys, one reserved per peer device (docs/modules/e2ee.md "One-time prekeys").
 * Reserving per device is what a prekey server gives Signal: only that peer can ever use the key.
 * Consumption is recorded by [CryptoSessionStore.save] in the same transaction as the session it
 * bootstrapped; [finishConsumed] then deletes the private halves.
 */
internal interface OneTimePreKeyStore {
    /**
     * The public half of the key reserved for [peerDeviceId], reserving a fresh one when it has
     * none. Reads only the database once reserved (it runs on every encrypt to the peer).
     */
    suspend fun offerFor(peerDeviceId: PeerId): OpkOffer

    /**
     * The key [id] if it is still reserved for [peerDeviceId] (with its private half), else null.
     * A reservation whose private half is confirmed absent is dropped (null); a keyring that cannot
     * answer throws [org.yapyap.crypto.CryptoException.KeyringUnavailable] (retry later).
     */
    suspend fun findReserved(id: OneTimePreKeyId, peerDeviceId: PeerId): LocalOneTimePreKey?

    /** Deletes the keyring entries and rows of consumed keys; a row stays until its key is gone. */
    suspend fun finishConsumed()

    /** Peers holding a reservation (banned-peer sweep). */
    suspend fun reservedPeers(): List<PeerId>

    /** Deletes every key reserved for [peerDeviceId] (keyring entries, then rows). */
    suspend fun forgetPeer(peerDeviceId: PeerId)

    /** Every key id held, for the keyring cleanup at wipe. */
    suspend fun ids(): List<OneTimePreKeyId>
}
