package org.yapyap.orchestrator.runtime.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.store.AccountSettingsReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.SpaceRailEntry
import org.yapyap.protocol.envelopes.AccountSetting
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.RoomFlag
import kotlin.time.Instant

/** [AccountSettingsService] over the settings the room projector commits from the self room. */
internal class DefaultAccountSettingsService(
    private val store: AccountSettingsReader,
    private val roomEvents: RoomEventProjector,
) : AccountSettingsService {

    private val _settings = MutableStateFlow<AccountSettings?>(null)
    override val settings: StateFlow<AccountSettings?> = _settings.asStateFlow()

    /** Reads and publishes as one step, or an older read could land last. */
    private val refreshMutex = Mutex()

    private var collectJob: Job? = null

    fun start(scope: CoroutineScope) {
        if (collectJob?.isActive == true) return
        collectJob = scope.launch {
            // Follows the changes before the first read, so none falls in between.
            launch(start = CoroutineStart.UNDISPATCHED) {
                roomEvents.stateChanges.collect { if (it is RoomStateChange.AccountSettingsChanged) refresh() }
            }
            refresh()
        }
    }

    fun stop() {
        collectJob?.cancel()
        collectJob = null
    }

    private suspend fun refresh() = refreshMutex.withLock { _settings.value = viewOf(store.all()) }

    private fun viewOf(stored: List<AccountSetting>): AccountSettings {
        val rooms = stored.filterIsInstance<AccountSetting.RoomFlagSet>().groupBy({ it.flag }, { it.roomId })
        return AccountSettings(
            hiddenRooms = rooms[RoomFlag.HIDDEN].orEmpty().toSet(),
            mutedRooms = rooms[RoomFlag.MUTED].orEmpty().toSet(),
            pinnedRooms = rooms[RoomFlag.PINNED].orEmpty().toSet(),
            spaceRail = stored.filterIsInstance<AccountSetting.SpaceRail>().singleOrNull()?.entries.orEmpty(),
            friendRequestCooldownDays = stored.filterIsInstance<AccountSetting.FriendRequestCooldown>().singleOrNull()?.days,
            seenFriendRequests = stored.filterIsInstance<AccountSetting.FriendRequestSeen>()
                .associate { it.accountId to it.sentAt },
            chosenStatus = stored.filterIsInstance<AccountSetting.ChosenStatus>().singleOrNull()?.status ?: ShownStatus.ONLINE,
        )
    }

    override suspend fun setRoomHidden(roomId: RoomId, hidden: Boolean): Outcome<AccountSettingsRefusal> =
        write(listOf(AccountSetting.RoomFlagSet(RoomFlag.HIDDEN, roomId, hidden)))

    override suspend fun setRoomMuted(roomId: RoomId, muted: Boolean): Outcome<AccountSettingsRefusal> =
        write(listOf(AccountSetting.RoomFlagSet(RoomFlag.MUTED, roomId, muted)))

    override suspend fun setRoomPinned(roomId: RoomId, pinned: Boolean): Outcome<AccountSettingsRefusal> =
        write(listOf(AccountSetting.RoomFlagSet(RoomFlag.PINNED, roomId, pinned)))

    override suspend fun setSpaceRail(entries: List<SpaceRailEntry>): Outcome<AccountSettingsRefusal> =
        write(listOf(AccountSetting.SpaceRail(entries)))

    override suspend fun setFriendRequestCooldown(days: Int): Outcome<AccountSettingsRefusal> =
        write(listOf(AccountSetting.FriendRequestCooldown(days)))

    override suspend fun markFriendRequestsSeen(requests: Map<AccountId, Instant>): Outcome<AccountSettingsRefusal> =
        write(seenOf(requests))

    override suspend fun setChosenStatus(status: ShownStatus): Outcome<AccountSettingsRefusal> =
        write(listOf(AccountSetting.ChosenStatus(status)))

    override suspend fun takeOver(old: AccountSettings): Outcome<AccountSettingsRefusal> {
        val settings = buildList {
            old.hiddenRooms.mapTo(this) { AccountSetting.RoomFlagSet(RoomFlag.HIDDEN, it, true) }
            old.mutedRooms.mapTo(this) { AccountSetting.RoomFlagSet(RoomFlag.MUTED, it, true) }
            old.pinnedRooms.mapTo(this) { AccountSetting.RoomFlagSet(RoomFlag.PINNED, it, true) }
            if (old.spaceRail.isNotEmpty()) add(AccountSetting.SpaceRail(old.spaceRail))
            old.friendRequestCooldownDays?.let { add(AccountSetting.FriendRequestCooldown(it)) }
            addAll(seenOf(old.seenFriendRequests))
        }
        val held = store.all().mapTo(HashSet()) { it.key }
        return publish(settings.filter { it.key !in held }, initial = true)
    }

    private fun seenOf(requests: Map<AccountId, Instant>): List<AccountSetting> =
        requests.map { (account, sentAt) -> AccountSetting.FriendRequestSeen(account, sentAt) }

    /** Whether [setting] says anything new beside the [held] ones; one that takes a value back does only where there is one. */
    private fun changes(held: Map<String?, AccountSetting>, setting: AccountSetting): Boolean =
        if (setting.isSet) held[setting.key] != setting else setting.key in held

    private suspend fun write(settings: List<AccountSetting>): Outcome<AccountSettingsRefusal> {
        val held = store.all().associateBy { it.key }
        return publish(settings.filter { changes(held, it) }, initial = false)
    }

    /**
     * Writes [settings], split over as many events as they need. A refusal may come after some were written: those are in
     * [AccountSettingsService.settings] all the same, and a repeated call writes only what is missing.
     */
    private suspend fun publish(settings: List<AccountSetting>, initial: Boolean): Outcome<AccountSettingsRefusal> =
        try {
            settings.chunked(RoomEventPayload.AccountSettingsSet.MAX_SETTINGS)
                .forEach { roomEvents.publishAccountSettings(it, initial) }
            if (settings.isNotEmpty()) refresh()
            Outcome.Published
        } catch (e: DagException) {
            AppLog.warn(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.APPEND_REFUSED,
                message = "Account settings not written while syncing",
                fields = mapOf("reason" to e.message),
            )
            Outcome.Refused(AccountSettingsRefusal.NOT_READY)
        }
}
