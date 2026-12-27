package org.yapyap.crypto.identity

import org.yapyap.crypto.CryptoException
import org.yapyap.crypto.keys.EncryptionPrivateKey
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.keys.SigningPrivateKey
import org.yapyap.crypto.store.KeyLookup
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
     * handshakes during its grace period). Null when we can't open a handshake with it, now or later:
     * it was deleted, was never ours, or the keyring lost its private half. Throws while the keyring can't answer.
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
        return when (val lookup = privateKeyStore.lookupKey(KeySlot.SignedPreKeyPrivate(id))) {
            is KeyLookup.Found -> LocalSignedPreKey(stored, EncryptionPrivateKey(lookup.key))
            KeyLookup.Unavailable -> throw CryptoException.KeyringUnavailable("signed prekey $id")
            KeyLookup.Absent -> {
                AppLog.error(
                    component = LogComponent.CRYPTO,
                    event = LogEvent.KEY_LOOKUP_MISS,
                    message = "The private half of our signed prekey is gone",
                    fields = mapOf("deviceId" to device, "signedPreKeyId" to id),
                )
                null
            }
        }
    }
}
