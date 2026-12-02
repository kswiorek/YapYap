package org.yapyap.crypto.store

import org.yapyap.crypto.keys.KeySlot

internal interface KeyStore {
    suspend fun putKey(slot: KeySlot, key: ByteArray)

    /** The key in [slot], or null when it cannot be read — absent and unavailable alike. */
    suspend fun getKey(slot: KeySlot): ByteArray?

    /**
     * The key in [slot], telling a confirmed absence apart from a keyring that cannot answer
     * right now. Callers that destroy state on a miss must use this, never [getKey].
     */
    suspend fun lookupKey(slot: KeySlot): KeyLookup

    /**
     * Removes [slot]. True when the key is gone afterwards (deleted, or confirmed absent); false
     * when the keyring could not delete it, so the caller keeps whatever names the slot and retries.
     */
    suspend fun deleteKey(slot: KeySlot): Boolean

    /**
     * Best-effort removal of the well-known slots ([KeySlot.wellKnown]).
     * OS keyrings offer no enumeration, so prekey slots are enumerated from the DB by the
     * wipe caller instead ([org.yapyap.orchestrator.boot.LocalStoreReset]); entries orphaned
     * from their rows linger — harmless, since fresh provisioning mints new ids and the
     * master-key wipe cryptographically retires the old DB.
     */
    suspend fun deleteAll()
}

/** Outcome of [KeyStore.lookupKey]. */
internal sealed interface KeyLookup {
    class Found(val key: ByteArray) : KeyLookup

    /** The keyring answered and the slot is empty. */
    data object Absent : KeyLookup

    /** The keyring could not answer (locked, unreachable); the key may still exist. */
    data object Unavailable : KeyLookup
}
