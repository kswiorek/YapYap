package org.yapyap.orchestrator.identity

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.router.Audience

/** Read side of the `accounts`/`devices` tables for orchestrator services. */
internal interface IdentityReader {
    suspend fun getAccountIdentity(accountId: AccountId): AccountIdentity?

    /** Chain-derived membership status, or null when absent (absence asserts nothing — treat as "not yet known", never "removed"). */
    suspend fun getAccountStatus(accountId: AccountId): IdentityStatus?

    /** Chain-derived device ban state, or null when absent (same absence semantics as [getAccountStatus]). */
    suspend fun getDeviceStatus(deviceId: PeerId): IdentityStatus?

    suspend fun getLocalDeviceIdentity(): DeviceIdentity?

    suspend fun getLocalAccountIdentity(): AccountIdentity?

    /** Local account's admin flag (false when absent; OWNER implies admin) — the sponsor's fail-fast read. */
    suspend fun isLocalAccountAdmin(): Boolean

    /** Local account's owner flag (false when absent) — the self-leave handover gate. */
    suspend fun isLocalAccountOwner(): Boolean

    /** Chain-derived admin flag for any account (false when absent — absence asserts nothing; OWNER implies admin). */
    suspend fun isAccountAdmin(accountId: AccountId): Boolean

    /** Chain-derived owner flag for any account (false when absent — absence asserts nothing). */
    suspend fun isAccountOwner(accountId: AccountId): Boolean

    /** The single OWNER account id, or null when no owner row is committed yet. */
    suspend fun getOwnerAccountId(): AccountId?

    /** Provisional bit of a device row (true when absent — unknown rows are unconfirmed by definition). */
    suspend fun isDeviceProvisional(deviceId: PeerId): Boolean

    /** The account's non-banned devices that [audience] includes. */
    suspend fun getAllPeerDevicesForAccount(accountId: AccountId, audience: Audience): List<PeerId>

    suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId?

    /** The device's type as its `AddDevice` declared it, or null when the device has no row. */
    suspend fun getDeviceType(deviceId: PeerId): DeviceType?

    /**
     * All accounts with their devices, any status (BANNED rows stay visible with their status) — the
     * roster source.
     */
    suspend fun getAllAccounts(): List<Account>

    /** Every account id with a row, any status: the cheap read behind the DM pair directory. */
    suspend fun getAllAccountIds(): Set<AccountId>
    suspend fun getActiveSignedPreKeyForDevice(deviceId: PeerId): SignedPreKey?

    /** The services the device's committed `SetDeviceServices` offers; empty without one. */
    suspend fun getDeviceServices(deviceId: PeerId): List<DeviceService>

    /** The services of every confirmed ACTIVE device of an ACTIVE account: what the network offers now. */
    suspend fun getActiveDeviceServices(): Map<PeerId, List<DeviceService>>

    /** The device's push target from the chain, or null when it has none this version can use. */
    suspend fun getPushTarget(deviceId: PeerId): PushTarget?

    /** The devices that may be able to push to [target], as routing's `DeviceDirectory` answers it. */
    suspend fun getPushProviders(target: PushTarget): List<PeerId>
}

/** Chain-derived identity writes. Handed only to the global fold's projector, the sole writer of these columns. */
internal interface IdentityWriter {
    /**
     * Upserts the chain-derived account columns (pub key, role, status, display name) and clears
     * `provisional` (the fold now carries the Add event). Preserves the local-only `is_local_account` flag.
     */
    suspend fun upsertChainAccount(
        accountId: AccountId,
        accountSigningPublicKey: SigningPublicKey?,
        role: AccountRole,
        status: IdentityStatus,
        displayName: String,
    )

    /**
     * Upserts the chain-derived device columns (binding, keys, type, declared endpoint, status)
     * and clears `provisional`. Preserves local-only columns (`is_local_device`, SPK pointer).
     * The endpoint the router has since observed lives in its own table and is untouched.
     * Committing the local device makes [accountId] the local account (the chain decides which
     * account a device belongs to), replacing a pre-confirmation stand-in account row.
     */
    suspend fun upsertChainDevice(
        deviceId: PeerId,
        accountId: AccountId,
        deviceType: DeviceType,
        torEndpoint: TorEndpoint,
        signingPublicKey: SigningPublicKey,
        encryptionPublicKey: EncryptionPublicKey,
        status: IdentityStatus,
    )

    /** Status flip to BANNED with admin revoked, keys stay resolvable. No-op when the row is absent. */
    suspend fun tombstoneAccount(accountId: AccountId)

    /**
     * Status flip to BANNED, keys stay resolvable. The device's services and push target are deleted with it: a
     * banned device offers nothing and is never woken. No-op when the row is absent.
     */
    suspend fun tombstoneDevice(deviceId: PeerId)

    /**
     * Makes [spk] the device's ACTIVE prekey (the fold's current one). For this device the
     * previous ACTIVE key is RETIRED, for a peer it is replaced. No-op when already ACTIVE or when
     * the device row is absent.
     */
    suspend fun setDeviceSignedPreKey(spk: SignedPreKey)

    /** Replaces the device's offered services with [services]; an empty list deletes them. */
    suspend fun replaceDeviceServices(deviceId: PeerId, services: List<DeviceService>)

    /**
     * Makes [target] the device's push target, the fold's current one, or deletes it when null. Takes a known kind
     * only (a [PushTarget.Unknown] is refused). No-op when the device row is absent.
     */
    suspend fun setDevicePushTarget(deviceId: PeerId, target: PushTarget?)
}

/**
 * Intro-time seeding of peer rows before the chain carries them. Handed only to onboarding, the
 * single writer of provisional rows; the fold clears `provisional` when it commits the Add event.
 */
internal interface ProvisionalIdentitySeeder {
    /** Insert-only (`provisional = true`); existing rows are left untouched. */
    suspend fun seedProvisionalPeerDevice(
        accountId: AccountId,
        deviceType: DeviceType,
        identity: DeviceIdentity,
        torEndpoint: TorEndpoint,
    )

    /** Insert-only, account half of [seedProvisionalPeerDevice] (`provisional = true`, ACTIVE). */
    suspend fun seedProvisionalPeerAccount(identity: AccountIdentity, role: AccountRole, displayName: String)
}
