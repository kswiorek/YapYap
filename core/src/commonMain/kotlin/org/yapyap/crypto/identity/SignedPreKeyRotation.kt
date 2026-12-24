package org.yapyap.crypto.identity

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.crypto.e2ee.CryptoSessionConfig
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.store.KeyStore
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.protocol.identity.SignedPreKeyId
import kotlin.time.Clock

/**
 * This device's side of signed-prekey rotation (docs/modules/e2ee.md "SPK rotation"): decides when a new
 * prekey is due, tracks its publication, and deletes retired prekeys after their grace period.
 * Activation and retirement are the fold's: a prekey becomes ACTIVE only when the chain says so.
 */
internal interface SignedPreKeyRotation {
    /**
     * The prekey to publish now: an unpublished PENDING one (or one published longer than a
     * rotation period ago that the fold never activated), else a freshly provisioned one when the
     * ACTIVE prekey is older than the rotation period, else null.
     */
    suspend fun dueForPublication(): SignedPreKey?

    /** Records that the `SetSignedPreKey` for [id] was appended. */
    suspend fun markPublished(id: SignedPreKeyId)

    /**
     * Deletes retired prekeys past `retiredSignedPreKeyRetention`: keyring entry, then row — the row
     * only once the key is confirmed gone, so a failed delete is retried on the next tick.
     */
    suspend fun pruneRetired()
}

internal class DefaultSignedPreKeyRotation(
    private val store: LocalIdentityStore,
    private val provisioning: IdentityProvisioning,
    private val keyStore: KeyStore,
    private val config: StateFlow<CryptoSessionConfig>,
    private val clock: Clock = Clock.System,
) : SignedPreKeyRotation {

    override suspend fun dueForPublication(): SignedPreKey? {
        val keys = store.getLocalSignedPreKeys()
        val cutoff = clock.now() - config.value.signedPreKeyRotation
        keys.firstOrNull { it.status == SignedPreKeyStatus.PENDING }?.let { pending ->
            val publishedAt = pending.publishedAt
            return if (publishedAt == null || publishedAt < cutoff) pending.preKey else null
        }
        val active = keys.firstOrNull { it.status == SignedPreKeyStatus.ACTIVE } ?: return null
        if ((active.activatedAt ?: active.createdAt) > cutoff) return null
        return provisioning.provisionPendingSignedPreKey().preKey
    }

    override suspend fun markPublished(id: SignedPreKeyId) {
        store.markSignedPreKeyPublished(id, clock.now())
    }

    override suspend fun pruneRetired() {
        val cutoff = clock.now() - config.value.retiredSignedPreKeyRetention
        for (key in store.getLocalSignedPreKeys()) {
            val retiredAt = key.retiredAt ?: continue
            if (key.status != SignedPreKeyStatus.RETIRED || retiredAt >= cutoff) continue
            // The row is the only record of the slot: keep it until the key is confirmed gone.
            if (!keyStore.deleteKey(KeySlot.SignedPreKeyPrivate(key.preKey.id))) continue
            store.deleteLocalSignedPreKey(key.preKey.id)
        }
    }
}
