package org.yapyap.crypto.identity

import org.yapyap.crypto.CryptoException
import org.yapyap.crypto.keys.EncryptionPrivateKey
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.keys.SigningPrivateKey
import org.yapyap.crypto.store.KeyStore
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.SignedPreKeyId

/** This device's private keys. Only crypto and protection (and setup, to sign the device binding) get it. */
internal interface LocalKeys {
    suspend fun localDeviceSigningKey(): SigningPrivateKey

    suspend fun localDeviceEncryptionKey(): EncryptionPrivateKey

    /** Only the account's first device holds the account key; any later device throws here. */
    suspend fun localAccountSigningKey(): SigningPrivateKey

    /**
     * One of this device's signed prekeys by wire id, in any state (a retired key still opens
     * handshakes during its grace period). Null when no such prekey of ours is stored — the key
     * was deleted or never ours. Throws when the row exists but its private half is missing.
     */
    suspend fun findLocalSignedPreKey(id: SignedPreKeyId): LocalSignedPreKey?
}

internal class DefaultLocalKeys(
    private val localIdentity: LocalIdentity,
    private val directory: PeerKeyDirectory,
    private val privateKeyStore: KeyStore,
) : LocalKeys {

    private suspend fun localPrivateKey(slot: KeySlot): ByteArray =
        privateKeyStore.getKey(slot) ?: throw CryptoException.MissingKey(slot.keyringName)

    override suspend fun localDeviceSigningKey(): SigningPrivateKey =
        SigningPrivateKey(localPrivateKey(KeySlot.DeviceSigningPrivate))

    override suspend fun localDeviceEncryptionKey(): EncryptionPrivateKey =
        EncryptionPrivateKey(localPrivateKey(KeySlot.DeviceEncryptionPrivate))

    override suspend fun localAccountSigningKey(): SigningPrivateKey =
        SigningPrivateKey(localPrivateKey(KeySlot.AccountSigningPrivate))

    override suspend fun findLocalSignedPreKey(id: SignedPreKeyId): LocalSignedPreKey? {
        val device = localIdentity.getLocalDeviceId()
        val stored = directory.getSignedPreKey(id) ?: return null
        if (stored.deviceId != device) return null
        // The DB row never carries private material — attach the keystore key so
        // responder paths (X3DH bootstrap) can actually decrypt with it.
        val privateKey = privateKeyStore.getKey(KeySlot.SignedPreKeyPrivate(id))
            ?: throw keyLookupMiss(device, "private half of signed prekey $id")
        return LocalSignedPreKey(stored, EncryptionPrivateKey(privateKey))
    }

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
