package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.session.ToastKind
import org.yapyap.orchestrator.runtime.settings.AccountSettings
import org.yapyap.orchestrator.runtime.settings.AccountSettingsRefusal
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.SpaceRailEntry

class AccountSettingsControllerTest {
    private val room = RoomId(Uuid.random())
    private val service = FakeAccountSettingsService()
    private val toasts = Channel<ToastKind>(Channel.UNLIMITED)

    private fun TestScope.controller() =
        AccountSettingsController(backgroundScope, service) { _, kind -> toasts.trySend(kind) }

    @Test
    fun roomFlags_areSetAndTakenBack() = runTest {
        val controller = controller()
        controller.setHidden(room, true)
        controller.setMuted(room, true)
        controller.setPinned(room, true)
        runCurrent()
        val rooms = setOf(room)
        assertEquals(AccountSettings(hiddenRooms = rooms, mutedRooms = rooms, pinnedRooms = rooms), service.now)

        controller.setHidden(room, false)
        controller.setMuted(room, false)
        controller.setPinned(room, false)
        runCurrent()
        assertEquals(AccountSettings(), service.now)
    }

    @Test
    fun updateSpaceRail_twiceAtOnce_theSecondBuildsOnTheFirst() = runTest {
        val controller = controller()
        val entries = List(2) { SpaceRailEntry.Space(SpaceId(RoomId(Uuid.random()))) }

        entries.forEach { entry -> controller.updateSpaceRail { it + entry } }
        runCurrent()

        assertEquals(entries, service.now.spaceRail)
    }

    @Test
    fun write_refused_showsAnError() = runTest {
        service.refusal = AccountSettingsRefusal.NOT_READY

        controller().setMuted(room, true)

        assertEquals(ToastKind.Error, awaitSignal { toasts.receive() })
        assertEquals(AccountSettings(), service.now)
    }
}
