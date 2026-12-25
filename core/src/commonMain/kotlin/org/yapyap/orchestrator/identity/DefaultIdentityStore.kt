package org.yapyap.orchestrator.identity

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.yapyap.crypto.identity.SignedPreKeyStatus
import org.yapyap.crypto.identity.StoredSignedPreKey
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.persistence.Accounts
import org.yapyap.persistence.Devices
import org.yapyap.persistence.Signed_prekeys
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.PushTargetKind
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.protocol.identity.SigningPublicKey
import kotlin.time.Clock
import kotlin.time.Instant
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.DeviceRole

internal class DefaultIdentityStore(
    private val database: YapYapDatabase,
    private val deviceType: DeviceType,
    private val defaults: DeviceRecordDefaults = DeviceRecordDefaults(),
    private val clock: Clock = Clock.System,
    private val dbDispatcher: CoroutineDispatcher = databaseDispatcher,
) : IdentityStore {

    override suspend fun getAccountIdentity(accountId: AccountId): AccountIdentity? =
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            val account = queries.selectAccountById(accountId).executeAsOneOrNull()

            if (account == null) {
                AppLog.debug(
                    component = LogComponent.DATABASE,
                    event = LogEvent.IDENTITY_ACCOUNT_RECORD_MISSING,
                    message = "Account identity record not found",
                    fields = mapOf("accountId" to accountId, "found" to false),
                )
                null
            } else {
                account.toIdentity()
            }
        }

    override suspend fun getAccountStatus(accountId: AccountId): IdentityStatus? =
        withContext(dbDispatcher) {
            database.identityQueries.selectAccountStatusById(accountId).executeAsOneOrNull()
        }

    override suspend fun getDeviceType(deviceId: PeerId): DeviceType? =
        withContext(dbDispatcher) {
            database.identityQueries.selectDeviceTypeById(deviceId).executeAsOneOrNull()
        }

    override suspend fun getDeviceRole(deviceId: PeerId): DeviceRole = roleOf(getDeviceType(deviceId))

    override suspend fun getDeviceServices(deviceId: PeerId): List<DeviceService> =
        withContext(dbDispatcher) {
            database.identityQueries.selectDeviceServices(deviceId).executeAsList()
                .map { DeviceService.decode(it.service_kind.toByte(), it.body) }
        }

    override suspend fun getActiveDeviceServices(): Map<PeerId, List<DeviceService>> =
        withContext(dbDispatcher) {
            database.identityQueries.selectActiveDeviceServices().executeAsList()
                .groupBy({ it.device_id }, { DeviceService.decode(it.service_kind.toByte(), it.body) })
        }

    override suspend fun replaceDeviceServices(deviceId: PeerId, services: List<DeviceService>) {
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            database.transaction {
                queries.deleteDeviceServices(deviceId)
                services.forEach { queries.insertDeviceService(deviceId, it.kindWire.toLong(), it.encodeBody()) }
            }
        }
    }

    override suspend fun getDeviceStatus(deviceId: PeerId): IdentityStatus? =
        withContext(dbDispatcher) {
            database.identityQueries.selectDeviceStatusById(deviceId).executeAsOneOrNull()
        }

    override suspend fun upsertChainAccount(
        accountId: AccountId,
        accountSigningPublicKey: SigningPublicKey?,
        role: AccountRole,
        status: IdentityStatus,
        displayName: String,
    ) {
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            database.transaction {
                val existing = queries.selectAccountById(accountId).executeAsOneOrNull()
                queries.putAccount(
                    account_id = accountId,
                    account_pub_key = accountSigningPublicKey,
                    is_local_account = existing?.is_local_account ?: false,
                    role = role,
                    status = status,
                    display_name = displayName,
                    provisional = false,
                )
            }
            AppLog.info(
                component = LogComponent.DATABASE,
                event = LogEvent.IDENTITY_ACCOUNT_RECORD_CREATED,
                message = "Committed chain-derived account identity record",
                fields = mapOf("accountId" to accountId, "role" to role, "status" to status),
            )
        }
    }

    override suspend fun upsertChainDevice(
        deviceId: PeerId,
        accountId: AccountId,
        deviceType: DeviceType,
        torEndpoint: TorEndpoint,
        signingPublicKey: SigningPublicKey,
        encryptionPublicKey: org.yapyap.protocol.identity.EncryptionPublicKey,
        status: IdentityStatus,
    ) {
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            var reboundFrom: AccountId? = null
            database.transaction {
                val existing = queries.selectDeviceById(deviceId).executeAsOneOrNull()
                queries.putDevice(
                    device_id = deviceId,
                    is_local_device = existing?.is_local_device ?: false,
                    account_id = accountId,
                    device_type = deviceType,
                    onion_address = torEndpoint.onionAddress,
                    onion_port = torEndpoint.port.toLong(),
                    signing_pub_key = signingPublicKey,
                    encryption_pub_key = encryptionPublicKey,
                    status = status,
                    provisional = false,
                )
                if (existing?.is_local_device == true) {
                    reboundFrom = rebindLocalAccountLocked(accountId)
                }
            }
            AppLog.info(
                component = LogComponent.DATABASE,
                event = LogEvent.IDENTITY_DEVICE_RECORD_CREATED,
                message = "Committed chain-derived device identity record",
                fields = mapOf("deviceId" to deviceId, "accountId" to accountId, "status" to status),
            )
            reboundFrom?.let { previous ->
                AppLog.info(
                    component = LogComponent.DATABASE,
                    event = LogEvent.IDENTITY_ACCOUNT_RECORD_CREATED,
                    message = "Local device confirmed under another account; local account rebound",
                    fields = mapOf("from" to previous, "to" to accountId),
                )
            }
        }
    }

    override suspend fun rebindLocalAccountToLocalDevice(): AccountId? =
        withContext(dbDispatcher) {
            val previous = database.transactionWithResult {
                val device = database.identityQueries.selectLocalDevice().executeAsOneOrNull()
                if (device == null || device.provisional) null else rebindLocalAccountLocked(device.account_id)
            }
            if (previous != null) {
                AppLog.info(
                    component = LogComponent.DATABASE,
                    event = LogEvent.IDENTITY_ACCOUNT_RECORD_CREATED,
                    message = "Local account rebound to the confirmed local device's account",
                    fields = mapOf("from" to previous),
                )
            }
            previous
        }

    /**
     * The chain is authoritative about which account our device belongs to: once it confirms
     * the local device under [accountId], that account is the local one. A device added to an
     * existing account starts on a key-less stand-in row (its account is only known from the
     * sponsor's AddDevice), which is replaced here: memberships carry over and the stand-in
     * row is dropped once nothing references it. Returns the previous local account id when it
     * changed. Must run inside a transaction, after [accountId]'s row is committed.
     */
    private fun rebindLocalAccountLocked(accountId: AccountId): AccountId? {
        val identity = database.identityQueries
        val previous = identity.selectLocalAccount().executeAsOneOrNull()?.account_id
        if (previous == accountId) return null
        if (identity.selectAccountById(accountId).executeAsOneOrNull() == null) return null
        identity.setLocalAccount(accountId)
        if (previous != null) {
            val rooms = database.roomQueries
            rooms.copyRoomMembersToAccount(toAccountId = accountId, fromAccountId = previous)
            rooms.deleteRoomMembersOfAccount(previous)
            identity.deleteAccountIfUnreferenced(previous)
        }
        return previous
    }

    override suspend fun tombstoneAccount(accountId: AccountId) {
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            database.transaction {
                val existing = queries.selectAccountById(accountId).executeAsOneOrNull() ?: return@transaction
                queries.putAccount(
                    account_id = existing.account_id,
                    account_pub_key = existing.account_pub_key,
                    is_local_account = existing.is_local_account,
                    role = AccountRole.MEMBER,
                    status = IdentityStatus.BANNED,
                    display_name = existing.display_name,
                    provisional = false,
                )
                queries.deleteDeviceServicesOfAccount(accountId)
            }
            AppLog.info(
                component = LogComponent.DATABASE,
                event = LogEvent.IDENTITY_ACCOUNT_RECORD_CREATED,
                message = "Tombstoned account identity record",
                fields = mapOf("accountId" to accountId),
            )
        }
    }

    override suspend fun tombstoneDevice(deviceId: PeerId) {
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            database.transaction {
                val existing = queries.selectDeviceById(deviceId).executeAsOneOrNull() ?: return@transaction
                queries.putDevice(
                    device_id = existing.device_id,
                    is_local_device = existing.is_local_device,
                    account_id = existing.account_id,
                    device_type = existing.device_type,
                    onion_address = existing.onion_address,
                    onion_port = existing.onion_port,
                    signing_pub_key = existing.signing_pub_key,
                    encryption_pub_key = existing.encryption_pub_key,
                    status = IdentityStatus.BANNED,
                    provisional = false,
                )
                queries.deleteDeviceServices(deviceId)
                queries.deleteDevicePushTarget(deviceId)
            }
            AppLog.info(
                component = LogComponent.DATABASE,
                event = LogEvent.IDENTITY_DEVICE_RECORD_CREATED,
                message = "Tombstoned device identity record",
                fields = mapOf("deviceId" to deviceId),
            )
        }
    }

    override suspend fun getDeviceIdentity(deviceId: PeerId): DeviceIdentity? =
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            val device = queries.selectDeviceById(deviceId).executeAsOneOrNull()

            if (device == null) {
                AppLog.debug(
                    component = LogComponent.DATABASE,
                    event = LogEvent.IDENTITY_DEVICE_RECORD_NOT_FOUND,
                    message = "Device identity record not found",
                    fields = mapOf("deviceId" to deviceId, "found" to false),
                )
                null
            } else {
                AppLog.debug(
                    component = LogComponent.DATABASE,
                    event = LogEvent.IDENTITY_DEVICE_RECORD_FOUND,
                    message = "Device identity record found",
                    fields = mapOf("deviceId" to deviceId, "found" to true),
                )
                device.toIdentity()
            }
        }

    override suspend fun getLocalDeviceIdentity(): DeviceIdentity? =
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            val device = queries.selectLocalDevice().executeAsOneOrNull()

            if (device == null) {
                AppLog.warn(
                    component = LogComponent.DATABASE,
                    event = LogEvent.IDENTITY_DEVICE_RECORD_NOT_FOUND,
                    message = "Local device identity record not found",
                )
                null
            } else {
                AppLog.debug(
                    component = LogComponent.DATABASE,
                    event = LogEvent.IDENTITY_DEVICE_RECORD_FOUND,
                    message = "Local device identity record found",
                )
                device.toIdentity()
            }
        }

    override suspend fun getLocalAccountIdentity(): AccountIdentity? =
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            val account = queries.selectLocalAccount().executeAsOneOrNull()

            if (account == null) {
                AppLog.warn(
                    component = LogComponent.DATABASE,
                    event = LogEvent.IDENTITY_ACCOUNT_RECORD_MISSING,
                    message = "Account local identity record not found",
                )
                null
            } else {
                account.toIdentity()
            }
        }

    override suspend fun insertLocalDevice(
        accountId: AccountId,
        identity: DeviceIdentity,
        provisional: Boolean,
    ) {
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            database.transaction {
                queries.putDevice(
                    device_id = identity.deviceId,
                    is_local_device = true,
                    account_id = accountId,
                    device_type = deviceType,
                    onion_address = defaults.onionAddress,
                    onion_port = defaults.onionPort,
                    signing_pub_key = identity.signingKey,
                    encryption_pub_key = identity.encryptionKey,
                    status = IdentityStatus.ACTIVE,
                    provisional = provisional,
                )
                identity.signedPreKey?.let { spk -> activateSignedPreKeyLocked(spk, isLocal = true) }
            }
            AppLog.info(
                component = LogComponent.DATABASE,
                event = LogEvent.IDENTITY_DEVICE_RECORD_CREATED,
                message = "Inserted/updated local device identity record",
                fields = mapOf("deviceId" to identity.deviceId, "accountId" to accountId),
            )
        }
    }

    override suspend fun insertLocalAccount(
        identity: AccountIdentity,
        role: AccountRole,
        provisional: Boolean,
    ) {
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            queries.putAccount(
                account_id = identity.accountId,
                account_pub_key = identity.signingKey,
                is_local_account = true,
                role = role,
                status = IdentityStatus.ACTIVE,
                display_name = identity.displayName,
                provisional = provisional,
            )
            AppLog.info(
                component = LogComponent.DATABASE,
                event = LogEvent.IDENTITY_ACCOUNT_RECORD_CREATED,
                message = "Inserted/updated local account identity record",
                fields = mapOf("accountId" to identity.accountId, "displayName" to identity.displayName),
            )
        }
    }

    override suspend fun isLocalAccountAdmin(): Boolean =
        withContext(dbDispatcher) {
            database.identityQueries.selectLocalAccountRole().executeAsOneOrNull()?.isAdmin ?: false
        }

    override suspend fun isLocalAccountOwner(): Boolean =
        withContext(dbDispatcher) {
            database.identityQueries.selectLocalAccountRole().executeAsOneOrNull() == AccountRole.OWNER
        }

    override suspend fun isAccountAdmin(accountId: AccountId): Boolean =
        withContext(dbDispatcher) {
            database.identityQueries.selectAccountRoleById(accountId).executeAsOneOrNull()?.isAdmin ?: false
        }

    override suspend fun isAccountOwner(accountId: AccountId): Boolean =
        withContext(dbDispatcher) {
            database.identityQueries.selectAccountRoleById(accountId).executeAsOneOrNull() == AccountRole.OWNER
        }

    override suspend fun getOwnerAccountId(): AccountId? =
        withContext(dbDispatcher) {
            database.identityQueries.selectOwnerAccountId().executeAsOneOrNull()
        }

    override suspend fun isDeviceProvisional(deviceId: PeerId): Boolean =
        withContext(dbDispatcher) {
            database.identityQueries.selectDeviceProvisionalById(deviceId).executeAsOneOrNull() ?: true
        }

    override suspend fun getDeclaredTorEndpoint(deviceId: PeerId): TorEndpoint? =
        withContext(dbDispatcher) {
            val device = database.identityQueries.selectDeviceById(deviceId).executeAsOneOrNull()
                ?: return@withContext null
            TorEndpoint(
                onionAddress = device.onion_address,
                port = device.onion_port.toInt(),
            )
        }

    override suspend fun insertPeerAccount(
        identity: AccountIdentity,
        role: AccountRole,
        status: IdentityStatus,
        displayName: String,
        provisional: Boolean,
    ) {
        withContext(dbDispatcher) {
            val queries = database.identityQueries

            queries.putAccount(
                account_id = identity.accountId,
                account_pub_key = identity.signingKey,
                is_local_account = false,
                role = role,
                status = status,
                display_name = displayName,
                provisional = provisional,
            )
        }
    }

    override suspend fun seedProvisionalPeerAccount(
        identity: AccountIdentity,
        role: AccountRole,
        displayName: String,
    ) {
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            database.transaction {
                // Insert-only: never clobber an existing row with intro data.
                if (queries.selectAccountById(identity.accountId).executeAsOneOrNull() != null) return@transaction
                queries.putAccount(
                    account_id = identity.accountId,
                    account_pub_key = identity.signingKey,
                    is_local_account = false,
                    role = role,
                    status = IdentityStatus.ACTIVE,
                    display_name = displayName,
                    provisional = true,
                )
            }
            AppLog.info(
                component = LogComponent.DATABASE,
                event = LogEvent.IDENTITY_ACCOUNT_RECORD_CREATED,
                message = "Seeded provisional peer account identity record",
                fields = mapOf("accountId" to identity.accountId),
            )
        }
    }

    override suspend fun insertPeerDevice(
        accountId: AccountId,
        deviceType: DeviceType,
        identity: DeviceIdentity,
        torEndpoint: TorEndpoint,
        provisional: Boolean,
    ) {
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            database.transaction {
                queries.putDevice(
                    device_id = identity.deviceId,
                    is_local_device = false,
                    account_id = accountId,
                    device_type = deviceType,
                    onion_address = torEndpoint.onionAddress,
                    onion_port = torEndpoint.port.toLong(),
                    signing_pub_key = identity.signingKey,
                    encryption_pub_key = identity.encryptionKey,
                    status = IdentityStatus.ACTIVE,
                    provisional = provisional,
                )
                identity.signedPreKey?.let { spk -> activateSignedPreKeyLocked(spk, isLocal = false) }
            }
        }
    }

    override suspend fun seedProvisionalPeerDevice(
        accountId: AccountId,
        deviceType: DeviceType,
        identity: DeviceIdentity,
        torEndpoint: TorEndpoint
    ) {
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            database.transaction {
                // Insert-only: never clobber an existing row with intro data.
                if (queries.selectDeviceById(identity.deviceId).executeAsOneOrNull() != null) return@transaction
                queries.putDevice(
                    device_id = identity.deviceId,
                    is_local_device = false,
                    account_id = accountId,
                    device_type = deviceType,
                    onion_address = torEndpoint.onionAddress,
                    onion_port = torEndpoint.port.toLong(),
                    signing_pub_key = identity.signingKey,
                    encryption_pub_key = identity.encryptionKey,
                    status = IdentityStatus.ACTIVE,
                    provisional = true,
                )
                identity.signedPreKey?.let { spk -> activateSignedPreKeyLocked(spk, isLocal = false) }
            }
            AppLog.info(
                component = LogComponent.DATABASE,
                event = LogEvent.IDENTITY_DEVICE_RECORD_CREATED,
                message = "Seeded provisional peer device identity record",
                fields = mapOf("deviceId" to identity.deviceId, "accountId" to accountId),
            )
        }
    }

    override suspend fun getSignedPreKey(id: SignedPreKeyId): SignedPreKey? =
        withContext(dbDispatcher) {
            database.identityQueries.selectSignedPreKeyById(id).executeAsOneOrNull()?.toSignedPreKey()
        }

    override suspend fun getActiveSignedPreKeyForDevice(deviceId: PeerId): SignedPreKey? =
        withContext(dbDispatcher) {
            database.identityQueries.selectActiveSignedPreKeyForDevice(deviceId).executeAsOneOrNull()?.toSignedPreKey()
        }

    override suspend fun getSignedPreKeyIds(deviceId: PeerId): List<SignedPreKeyId> =
        withContext(dbDispatcher) {
            database.identityQueries.selectSignedPreKeyIdsForDevice(deviceId).executeAsList()
        }

    override suspend fun insertPendingSignedPreKey(spk: SignedPreKey, createdAt: Instant) {
        withContext(dbDispatcher) {
            database.identityQueries.insertSignedPreKey(
                spk_id = spk.id,
                device_id = spk.deviceId,
                public_key = spk.publicKey,
                signature = spk.signature,
                status = SignedPreKeyStatus.PENDING,
                created_at_epoch_seconds = createdAt,
                activated_at_epoch_seconds = null,
                retired_at_epoch_seconds = null,
                published_at_epoch_seconds = null,
            )
        }
    }

    override suspend fun getLocalSignedPreKeys(): List<StoredSignedPreKey> =
        withContext(dbDispatcher) {
            val local = database.identityQueries.selectLocalDevice().executeAsOneOrNull()
                ?: return@withContext emptyList()
            database.identityQueries.selectSignedPreKeysForDevice(local.device_id).executeAsList().map {
                StoredSignedPreKey(
                    preKey = it.toSignedPreKey(),
                    status = it.status,
                    createdAt = it.created_at_epoch_seconds,
                    activatedAt = it.activated_at_epoch_seconds,
                    retiredAt = it.retired_at_epoch_seconds,
                    publishedAt = it.published_at_epoch_seconds,
                )
            }
        }

    override suspend fun markSignedPreKeyPublished(id: SignedPreKeyId, publishedAt: Instant) {
        withContext(dbDispatcher) {
            database.identityQueries.markSignedPreKeyPublished(publishedAt = publishedAt, spkId = id)
        }
    }

    override suspend fun deleteLocalSignedPreKey(id: SignedPreKeyId) {
        withContext(dbDispatcher) {
            database.identityQueries.deleteSignedPreKey(id)
        }
    }

    override suspend fun setDeviceSignedPreKey(spk: SignedPreKey) {
        withContext(dbDispatcher) {
            var changed = false
            database.transaction {
                val device = database.identityQueries.selectDeviceById(spk.deviceId).executeAsOneOrNull()
                    ?: return@transaction
                changed = activateSignedPreKeyLocked(spk, isLocal = device.is_local_device)
            }
            if (changed) {
                AppLog.info(
                    component = LogComponent.DATABASE,
                    event = LogEvent.IDENTITY_DEVICE_RECORD_CREATED,
                    message = "Updated device signed prekey",
                    fields = mapOf("deviceId" to spk.deviceId, "signedPreKeyId" to spk.id),
                )
            }
        }
    }

    override suspend fun setDevicePushTarget(deviceId: PeerId, target: PushTarget?) {
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            val written = database.transactionWithResult {
                val known = queries.selectDeviceStatusById(deviceId).executeAsOneOrNull() != null
                if (!known) return@transactionWithResult false
                when (target) {
                    null -> queries.deleteDevicePushTarget(deviceId)
                    is PushTarget.Fcm -> queries.putDevicePushTarget(
                        device_id = deviceId,
                        target_kind = target.kindWire.toLong(),
                        project_id = target.projectId,
                        token_or_endpoint = target.token,
                        p256dh_pub_key = null,
                        auth_secret = null,
                    )

                    is PushTarget.UnifiedPush -> queries.putDevicePushTarget(
                        device_id = deviceId,
                        target_kind = target.kindWire.toLong(),
                        project_id = null,
                        token_or_endpoint = target.endpointUrl,
                        p256dh_pub_key = target.p256dhPublicKey,
                        auth_secret = target.authSecret,
                    )

                    is PushTarget.Alert -> queries.putDevicePushTarget(
                        device_id = deviceId,
                        target_kind = target.kindWire.toLong(),
                        project_id = null,
                        token_or_endpoint = target.endpointUrl,
                        p256dh_pub_key = null,
                        auth_secret = null,
                    )

                    is PushTarget.Unknown ->
                        throw IllegalArgumentException("a push target of an unknown kind is not committed")
                }
                true
            }
            if (written) {
                AppLog.info(
                    component = LogComponent.DATABASE,
                    event = LogEvent.IDENTITY_DEVICE_RECORD_CREATED,
                    message = "Committed a device's push target",
                    // The kind only: a token or endpoint lets its holder push to the device.
                    fields = mapOf("deviceId" to deviceId, "targetKind" to target?.kindWire),
                )
            }
        }
    }

    override suspend fun getPushTarget(deviceId: PeerId): PushTarget? =
        withContext(dbDispatcher) {
            val queries = database.identityQueries
            queries.selectDevicePushTarget(deviceId) { _, kind, project, tokenOrEndpoint, p256dh, auth ->
                when (PushTargetKind.fromWireValue(kind.toByte())) {
                    PushTargetKind.FCM -> PushTarget.Fcm(
                        projectId = requireNotNull(project) { "stored FCM push target without a project" },
                        token = tokenOrEndpoint,
                    )

                    PushTargetKind.UNIFIED_PUSH -> PushTarget.UnifiedPush(
                        endpointUrl = tokenOrEndpoint,
                        p256dhPublicKey = requireNotNull(p256dh) { "stored UnifiedPush target without p256dh" },
                        authSecret = requireNotNull(auth) { "stored UnifiedPush target without auth" },
                    )

                    PushTargetKind.ALERT -> PushTarget.Alert(endpointUrl = tokenOrEndpoint)

                    null -> error("stored push target of unknown kind $kind")
                }
            }.executeAsOneOrNull()
        }

    override suspend fun getPushProviders(target: PushTarget): List<PeerId> = when (target) {
        is PushTarget.Fcm -> getActiveDeviceServices()
            .filterValues { DeviceService.pushGatewayIn(it)?.fcm?.projectId == target.projectId }
            .keys.toList()

        is PushTarget.UnifiedPush, is PushTarget.Alert -> withContext(dbDispatcher) {
            database.identityQueries.selectActiveDeviceIds(FORWARDING_TYPES).executeAsList()
        }

        is PushTarget.Unknown -> emptyList()
    }

    override suspend fun getAllDeviceIds(): List<PeerId> =
        withContext(dbDispatcher) {
            database.identityQueries.selectAllDeviceIds().executeAsList()
        }

    override suspend fun getAllActiveDeviceIds(audience: Audience): List<PeerId> =
        withContext(dbDispatcher) {
            database.identityQueries.selectActiveDeviceIds(typesIn(audience)).executeAsList()
        }

    override suspend fun getAllAccountIds(): Set<AccountId> =
        withContext(dbDispatcher) {
            database.identityQueries.selectAllAccountIds().executeAsList().toSet()
        }

    override suspend fun getAllAccounts(): List<Account> =
        withContext(dbDispatcher) {
            database.transactionWithResult {
                val devicesByAccount = database.identityQueries.selectAllDevices().executeAsList()
                    .groupBy({ it.account_id }) {
                        AccountDevice(
                            identity = it.toIdentity(),
                            declaredEndpoint = TorEndpoint(it.onion_address, it.onion_port.toInt()),
                            deviceType = it.device_type,
                            status = it.status,
                            isLocal = it.is_local_device,
                            provisional = it.provisional,
                        )
                    }
                database.identityQueries.selectAllAccounts().executeAsList().map {
                    Account(
                        identity = it.toIdentity(),
                        role = it.role,
                        status = it.status,
                        isLocal = it.is_local_account,
                        devices = devicesByAccount[it.account_id].orEmpty(),
                    )
                }
            }
        }

    override suspend fun getAllPeerDevicesForAccount(accountId: AccountId, audience: Audience): List<PeerId> =
        withContext(dbDispatcher) {
            database.identityQueries.selectDevicesByAccountId(accountId, typesIn(audience)).executeAsList()
        }

    override suspend fun getAllPeerDevicesForAccounts(accountIds: Collection<AccountId>, audience: Audience): List<PeerId> =
        withContext(dbDispatcher) {
            database.identityQueries.selectDevicesByAccountIds(accountIds, typesIn(audience)).executeAsList()
        }

    /** The device types whose role [audience] includes. */
    private fun typesIn(audience: Audience): List<DeviceType> = when (audience) {
        Audience.EVERYONE -> DeviceType.entries
        Audience.USERS -> DeviceType.entries.filter { roleOf(it) == DeviceRole.USER }
    }

    private fun roleOf(type: DeviceType?): DeviceRole =
        if (type == DeviceType.HEADLESS) DeviceRole.RELAY else DeviceRole.USER

    override suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId? =
        withContext(dbDispatcher) {
            database.identityQueries
                .selectAccountIdByDeviceId(deviceId)
                .executeAsOneOrNull()
        }


    /**
     * Makes [spk] the device's ACTIVE prekey; returns false when it already was. This device's
     * previous ACTIVE row is RETIRED (kept for the grace period) and a matching PENDING row is
     * promoted; a peer keeps only its current row. Must run inside a transaction on [dbDispatcher].
     */
    private fun activateSignedPreKeyLocked(spk: SignedPreKey, isLocal: Boolean): Boolean {
        val queries = database.identityQueries
        val active = queries.selectActiveSignedPreKeyForDevice(spk.deviceId).executeAsOneOrNull()
        if (active?.spk_id == spk.id) return false
        val now = clock.now()
        if (isLocal) {
            active?.let { queries.retireSignedPreKey(retiredAt = now, spkId = it.spk_id) }
            if (queries.selectSignedPreKeyById(spk.id).executeAsOneOrNull() != null) {
                queries.activateSignedPreKey(activatedAt = now, spkId = spk.id)
                return true
            }
            // The chain names a prekey of ours we no longer hold (its row is gone, so its private
            // half most likely too): handshakes against it will DEFER until the next rotation.
            AppLog.warn(
                component = LogComponent.DATABASE,
                event = LogEvent.KEY_LOOKUP_MISS,
                message = "Chain activated a local signed prekey with no stored row",
                fields = mapOf("deviceId" to spk.deviceId, "signedPreKeyId" to spk.id),
            )
        } else {
            queries.deleteSignedPreKeysForDevice(spk.deviceId)
        }
        queries.insertSignedPreKey(
            spk_id = spk.id,
            device_id = spk.deviceId,
            public_key = spk.publicKey,
            signature = spk.signature,
            status = SignedPreKeyStatus.ACTIVE,
            created_at_epoch_seconds = now,
            activated_at_epoch_seconds = now,
            retired_at_epoch_seconds = null,
            published_at_epoch_seconds = null,
        )
        return true
    }

    private fun Accounts.toIdentity(): AccountIdentity =
        AccountIdentity(accountId = account_id, displayName = display_name, signingKey = account_pub_key)

    /** Must run on [dbDispatcher]. */
    private fun Devices.toIdentity(): DeviceIdentity =
        DeviceIdentity(
            deviceId = device_id,
            signingKey = signing_pub_key,
            encryptionKey = encryption_pub_key,
            signedPreKey = database.identityQueries.selectActiveSignedPreKeyForDevice(device_id)
                .executeAsOneOrNull()?.toSignedPreKey(),
        )

    private fun Signed_prekeys.toSignedPreKey(): SignedPreKey =
        SignedPreKey(id = spk_id, deviceId = device_id, publicKey = public_key, signature = signature)

    private companion object {
        /** The device types that forward UnifiedPush wakes unless their user turned it off; phones start with it off. */
        val FORWARDING_TYPES = listOf(DeviceType.DESKTOP, DeviceType.HEADLESS)
    }
}
