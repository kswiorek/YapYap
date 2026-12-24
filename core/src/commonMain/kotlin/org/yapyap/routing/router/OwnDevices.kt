package org.yapyap.routing.router

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.RoomId

/**
 * What the account's devices tell each other while they are linked (docs/modules/mobile/push-notifications.md §5): where its
 * user is, and which ringing calls they declined. No other account learns any of it. A device whose links all close is
 * forgotten a little later ([RouterConfig.ownDeviceGrace], [RouterConfig.ownDeviceDeclinesKept]); one that logs off no
 * longer counts as active at once.
 */
internal interface OwnDevices {
    /** Whether another desktop of the account says its user is active there. */
    val activeElsewhere: StateFlow<Boolean>

    /**
     * The rooms whose call the user declined on another device. One leaves the set when that device says the call is over,
     * or, with the device gone, once the call is too old to ring.
     */
    val declinedElsewhere: StateFlow<Set<RoomId>>

    /** Says whether the user is active here and this device takes care of their alerts. Only a desktop says so. */
    fun setActive(active: Boolean)

    /** Says which calls the user declined here; all of them, each time. */
    fun setDeclined(rooms: Set<RoomId>)
}
