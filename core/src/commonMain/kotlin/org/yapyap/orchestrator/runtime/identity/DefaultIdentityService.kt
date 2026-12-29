package org.yapyap.orchestrator.runtime.identity

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.identity.Account
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.store.MetadataReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.routing.router.Presence

/**
 * Read-only GUI roster over the chain-derived identity tables: accounts with
 * their devices, account-level presence, and the local account. No mutations,
 * no pre-checks, no outcomes — pure reads assembled from the identity rows,
 * refreshed off the projector's stateChanges (roster), the router's
 * accountStatuses and this device's own status.
 *
 * Provisional rows are included unflagged (the established-node invariant says
 * they don't exist outside onboarding); BANNED rows stay visible with their
 * status — the admin UI and message rendering both need them.
 */
internal class DefaultIdentityService(
    private val identityReader: IdentityReader,
    private val presence: Presence,
    private val projector: GlobalEventProjector,
    /** What this device says of its user; the router reports what all other devices say. */
    private val ownStatus: StateFlow<ShownStatus?>,
    private val metadata: MetadataReader,
) : IdentityService {

    private val _accounts = MutableStateFlow<List<AccountView>>(emptyList())
    override val accounts: StateFlow<List<AccountView>> = _accounts.asStateFlow()

    private val _localAccount = MutableStateFlow<AccountView?>(null)
    override val localAccount: StateFlow<AccountView?> = _localAccount.asStateFlow()

    private val statuses = MutableStateFlow<Map<AccountId, ShownStatus>>(emptyMap())

    private var collectJob: Job? = null

    fun start(scope: CoroutineScope) {
        if (collectJob?.isActive == true) return
        collectJob = scope.launch {
            refresh()
            launch {
                presence.accountStatuses.collect {
                    statuses.value = it
                    refresh()
                }
            }
            launch { ownStatus.collect { refresh() } }
            launch { projector.stateChanges.collect { refresh() } }
        }
    }

    fun stop() {
        collectJob?.cancel()
        collectJob = null
    }

    override suspend fun account(accountId: AccountId): AccountView? {
        val row = identityReader.getAllAccounts().firstOrNull { it.accountId == accountId } ?: return null
        return viewOf(row, identityReader.getActiveDeviceServices())
    }

    override val profileChanges: Flow<AccountId> = projector.stateChanges
        .filterIsInstance<IdentityStateChange.AccountMetadataChanged>()
        .map { it.accountId }

    override suspend fun profile(accountId: AccountId): AccountProfile? {
        val identity = identityReader.getAccountIdentity(accountId) ?: return null
        val subject = MetadataSubject.Account(accountId)
        val media = metadata.mediaOf(subject, RoomId.GLOBAL).associateBy { it.key }
        return AccountProfile(
            accountId = accountId,
            displayName = identity.displayName,
            fields = metadata.entriesOf(subject, RoomId.GLOBAL).associate { it.key to checkNotNull(it.value) },
            avatar = media[MetadataBounds.AVATAR_KEY]?.let { profileImageOf(it.ref) },
            background = media[MetadataBounds.BACKGROUND_KEY]?.let { profileImageOf(it.ref) },
        )
    }

    private suspend fun refresh() {
        val rows = identityReader.getAllAccounts()
        val services = identityReader.getActiveDeviceServices()
        val views = rows
            .map { row -> viewOf(row, services) }
            .sortedWith(compareBy({ it.displayName }, { it.accountId.id }))
        _accounts.value = views
        _localAccount.value = views.firstOrNull { it.isLocal }
    }

    private fun viewOf(
        row: Account,
        services: Map<PeerId, List<DeviceService>>,
    ): AccountView {
        val deviceViews = row.devices
            .map {
                DeviceView(
                    deviceId = it.deviceId,
                    torEndpoint = when {
                        it.status == IdentityStatus.BANNED -> null
                        // This device's own endpoint is what Tor published, not the declared one.
                        it.isLocal -> runCatching { presence.localTorEndpoint() }.getOrDefault(it.declaredEndpoint)
                        else -> it.declaredEndpoint
                    },
                    deviceType = it.deviceType,
                    status = it.status,
                    isLocal = it.isLocal,
                    provisional = it.provisional,
                    offeredIceServerUrls = services[it.deviceId].orEmpty()
                        .filterIsInstance<DeviceService.IceServer>()
                        .flatMap { server -> server.urls },
                )
            }
            .sortedBy { it.deviceId.id }
        return AccountView(
            accountId = row.accountId,
            displayName = row.displayName,
            role = row.role,
            status = row.status,
            isLocal = row.isLocal,
            availability = listOfNotNull(statuses.value[row.accountId], ownStatus.value.takeIf { row.isLocal })
                .minOrNull() ?: ShownStatus.OFFLINE,
            devices = deviceViews,
        )
    }
}
