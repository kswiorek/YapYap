package org.yapyap.testfixtures

import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.routing.router.OwnDevices

/** The account's other devices as a test sets them; what this device tells them is recorded. */
internal class FakeOwnDevices : OwnDevices {
    override val activeElsewhere = MutableStateFlow(false)
    override val declinedElsewhere = MutableStateFlow<Set<RoomId>>(emptySet())

    /** Every activity told, in order. */
    val activity = mutableListOf<Boolean>()

    /** The declined calls told last. */
    var declined: Set<RoomId> = emptySet()
        private set

    /** The messages of each [wakePhones] call. */
    val woken = mutableListOf<Set<MessageId>>()

    override fun setActive(active: Boolean) {
        activity += active
    }

    override fun setDeclined(rooms: Set<RoomId>) {
        declined = rooms
    }

    override fun wakePhones(messages: Collection<MessageId>) {
        woken += messages.toSet()
    }
}
