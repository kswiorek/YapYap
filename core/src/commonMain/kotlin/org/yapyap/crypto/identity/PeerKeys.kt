package org.yapyap.crypto.identity

import org.yapyap.crypto.CryptoException
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.protocol.identity.SignedPreKeyId

/** Read-only view of peers' public identity material, declared by crypto for the identity store to implement. */
internal interface PeerKeyDirectory {
    suspend fun getDeviceIdentity(deviceId: PeerId): DeviceIdentity?

    suspend fun getSignedPreKey(id: SignedPreKeyId): SignedPreKey?

    suspend fun getActiveSignedPreKeyForDevice(deviceId: PeerId): SignedPreKey?

    /** Owning account of a device, or null when unknown. */
    suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId?

    /** Chain-derived status of a device (`BANNED` once a ban folds), or null when unknown. */
    suspend fun getDeviceStatus(deviceId: PeerId): IdentityStatus?
}

/** Peers' public keys, resolved strictly: a missing record throws [CryptoException]. */
internal interface PeerKeys {
    suspend fun resolvePeerIdentity(deviceId: PeerId): DeviceIdentity

    /** The peer's keys for an X3DH handshake (its active signed prekey), with the prekey signature verified. */
    suspend fun resolvePeerPreKeyBundle(deviceId: PeerId): PeerPreKeyBundle

    /**
     * Id of the peer's active signed prekey, or null when none is stored. A cheap read with no
     * signature check, for spotting a handshake made against a prekey the peer has since rotated.
     */
    suspend fun currentSignedPreKeyId(deviceId: PeerId): SignedPreKeyId?

    /** Owning account of a device, or null when unknown. */
    suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId?
}

internal class DefaultPeerKeys(
    private val cryptoProvider: CryptoProvider,
    private val directory: PeerKeyDirectory,
) : PeerKeys {

    override suspend fun resolvePeerIdentity(deviceId: PeerId): DeviceIdentity {
        val device = directory.getDeviceIdentity(deviceId)
        if (device == null) {
            val e = CryptoException.MissingDeviceRecord(deviceId.id)
            AppLog.error(
                component = LogComponent.CRYPTO,
                event = LogEvent.IDENTITY_DEVICE_RECORD_MISSING,
                message = "Missing peer record",
                fields = mapOf("deviceId" to deviceId),
                throwable = e,
            )
            throw e
        }
        // No key re-verification here: chain rows are authenticated by the global fold at
        // commit time (account binding signature over both keys), and provisional intro rows
        // arrive over AEAD under the one-time onboarding secret. The device self-signature
        // this check used to verify is gone (it shared its column with the account signature
        // and could never verify for chain-folded rows).
        return device
    }

    override suspend fun resolvePeerPreKeyBundle(deviceId: PeerId): PeerPreKeyBundle {
        val device = resolvePeerIdentity(deviceId)
        val signedPreKey = device.signedPreKey
            ?: throw keyLookupMiss(deviceId, "active signed prekey of device $deviceId")
        if (!cryptoProvider.verifyDetached(device.signingKey, signedPreKey.publicKey.bytes, signedPreKey.signature)) {
            val e =
                CryptoException.IncompleteRecord("Device ${deviceId.id} keySignature verification failed, cannot verify device identity.")
            AppLog.error(
                component = LogComponent.CRYPTO,
                event = LogEvent.IDENTITY_DEVICE_RECORD_MISSING,
                message = "Incomplete peer record, signedPreKey verification failed",
                fields = mapOf("deviceId" to deviceId),
                throwable = e,
            )
            throw e
        }
        return PeerPreKeyBundle(identityKey = device.encryptionKey, signedPreKey = signedPreKey)
    }

    override suspend fun currentSignedPreKeyId(deviceId: PeerId): SignedPreKeyId? =
        directory.getActiveSignedPreKeyForDevice(deviceId)?.id

    override suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId? =
        directory.getAccountIdForDevice(deviceId)

    private fun keyLookupMiss(deviceId: PeerId, what: String): CryptoException.MissingKey =
        CryptoException.MissingKey(what).also {
            AppLog.error(
                component = LogComponent.CRYPTO,
                event = LogEvent.KEY_LOOKUP_MISS,
                message = "Key lookup failed: $what",
                fields = mapOf("deviceId" to deviceId),
                throwable = it,
            )
        }
}
