package org.yapyap.orchestrator.runtime.call

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.envelopes.CallFlags
import org.yapyap.protocol.envelopes.CallPresenceState
import org.yapyap.protocol.envelopes.CallVideoLimit
import org.yapyap.protocol.envelopes.CallWatch
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.call.port.CallPresenceSnapshotProvider
import kotlin.time.Clock
import kotlin.time.Instant

/** The one call this device is in, and how it shows there (docs/modules/av/design.md §4.1). */
internal data class OwnCall(
    val roomId: RoomId,
    val joinedAt: Instant,
    val flags: CallFlags,
    val watching: List<CallWatch>,
    val receiving: CallVideoLimit,
)

/**
 * This device's own place in a call: written by the call service, read by the router's link-up
 * snapshot. Kept apart from the call service so the router can be built before it.
 */
internal class LocalCallState(
    private val roomRepository: RoomRepository,
    private val clock: Clock,
    private val config: StateFlow<OrchestratorConfig>,
) : CallPresenceSnapshotProvider {
    private val ownFlow = MutableStateFlow<OwnCall?>(null)
    val own: StateFlow<OwnCall?> = ownFlow.asStateFlow()

    fun set(own: OwnCall?) {
        ownFlow.value = own
    }

    /** [own] as a presence packet, [state] JOINED or LEFT, its join time relative to now. */
    fun presenceOf(own: OwnCall, state: CallPresenceState): SystemPayload.CallPresence =
        SystemPayload.CallPresence(
            roomId = own.roomId,
            state = state,
            joinedAgoMillis = (clock.now() - own.joinedAt).inWholeMilliseconds.coerceAtLeast(0),
            flags = own.flags,
            watching = own.watching,
            intervalMillis = config.value.callPresenceInterval.inWholeMilliseconds.toInt(),
            sentAt = clock.now(),
            receiving = own.receiving,
        )

    override suspend fun callPresenceFor(account: AccountId): List<SystemPayload.CallPresence> {
        val current = ownFlow.value ?: return emptyList()
        if (roomRepository.memberRowOf(current.roomId, account)?.status != RoomMemberStatus.ACTIVE) return emptyList()
        return listOf(presenceOf(current, CallPresenceState.JOINED))
    }
}
