package org.yapyap.gui.session

import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

class DesktopNotificationSinkTest {
    /** Records each raised notification as (the id it replaces, its title), and gives out ids from 1. */
    private class FakeNotifications : FreedesktopNotifications {
        val raised = mutableListOf<Pair<Int, String>>()
        val closed = mutableListOf<Int>()

        override fun raise(
            appName: String,
            replacesId: UInt32,
            appIcon: String,
            summary: String,
            body: String,
            actions: List<String>,
            hints: Map<String, Variant<*>>,
            expireTimeout: Int,
        ): UInt32 {
            raised += replacesId.toInt() to summary
            return if (replacesId.toInt() != 0) replacesId else UInt32(raised.size.toLong())
        }

        override fun closeNotification(id: UInt32) {
            closed += id.toInt()
        }

        override fun getObjectPath(): String = "/org/freedesktop/Notifications"
    }

    private val server = FakeNotifications()
    private val sink = DesktopNotificationSink(server)
    private val room = RoomId(Uuid.random())

    private fun notify(title: String, update: Boolean = false, room: RoomId = this.room) =
        sink.notify(NotificationKind.MESSAGE, room, NotificationContent(title, "body", update = update))

    /** A dbus-java proxy handles a call named like one of [Object]'s methods itself, so the server never gets it. */
    @Test
    fun notificationsInterface_hasNoMethodNamedLikeOneOfObjects() {
        val ofObject = Any::class.java.declaredMethods.map { it.name }.toSet()
        val declared = FreedesktopNotifications::class.java.declaredMethods.map { it.name }
        assertEquals(emptyList(), declared.filter { it in ofObject })
    }

    @Test
    fun notify_newsInTheSameRoom_closesTheOldOneAndIsRaisedAnew() {
        notify("one")
        notify("two")
        assertEquals(listOf(0 to "one", 0 to "two"), server.raised)
        assertEquals(listOf(1), server.closed)
    }

    @Test
    fun notify_update_replacesTheOneShown() {
        notify("one")
        notify("two", update = true)
        assertEquals(listOf(0 to "one", 1 to "two"), server.raised)
        assertEquals(emptyList(), server.closed)
    }

    @Test
    fun notify_anotherRoom_leavesTheFirstAlone() {
        notify("one")
        notify("two", room = RoomId(Uuid.random()))
        assertEquals(listOf(0 to "one", 0 to "two"), server.raised)
        assertEquals(emptyList(), server.closed)
    }

    @Test
    fun click_tellsTheRoomAndTheTokenOfThatNotification() {
        val clicked = mutableListOf<Pair<RoomId, String?>>()
        sink.onClick = { room, token -> clicked += room to token }
        val other = RoomId(Uuid.random())
        notify("one")
        notify("two", room = other)

        sink.onToken(UInt32(2), "token")
        sink.onAction(UInt32(2))
        sink.onAction(UInt32(1))
        // Another program's.
        sink.onAction(UInt32(7))

        assertEquals(listOf(other to "token", room to null), clicked)
    }

    @Test
    fun clear_closesTheLastOneRaised() {
        notify("one")
        notify("two")
        sink.clear(NotificationKind.MESSAGE, room)
        assertEquals(listOf(1, 2), server.closed)
    }
}
