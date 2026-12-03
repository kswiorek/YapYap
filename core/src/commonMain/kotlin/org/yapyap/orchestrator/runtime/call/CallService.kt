package org.yapyap.orchestrator.runtime.call

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.RoomId

/**
 * Calls as the GUI sees them (docs/av/design.md §12.2): every live call this device can see, the one it is
 * in, and the ones ringing here. A room has at most one call, which is just the set of its participants;
 * calling someone is joining the room's call. Presence-only for now: no media is connected yet.
 */
public interface CallService {
    /** Every live call this device can see, from presence: sidebars, DM headers, "join" buttons. */
    public val calls: StateFlow<Map<RoomId, RoomCall>>

    /** The call this device is in; null when not in one. */
    public val current: StateFlow<CurrentCall?>

    /** Rooms ringing on this device now (§5); a declined room drops out until its call ends. */
    public val ringing: StateFlow<Set<RoomId>>

    /** Joins [roomId]'s call, leaving the current one first. Never refused for a missing direct connection. */
    public suspend fun join(roomId: RoomId): JoinResult

    /** Leaves the current call; a no-op when not in one. */
    public suspend fun leave()

    /** Stops [roomId] ringing on this device only; other devices of the account keep ringing. */
    public suspend fun decline(roomId: RoomId)

    /** Self mute, kept across calls. */
    public suspend fun setMuted(muted: Boolean)

    /** Self deafen, kept across calls; deafened implies muted, and undeafening restores the self-mute. */
    public suspend fun setDeafened(deafened: Boolean)
}
