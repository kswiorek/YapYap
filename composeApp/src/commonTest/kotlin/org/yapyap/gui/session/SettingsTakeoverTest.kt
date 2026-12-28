package org.yapyap.gui.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.prefs.SpaceRail
import org.yapyap.gui.prefs.SpaceRailEntry
import org.yapyap.gui.prefs.UiPreferences
import org.yapyap.gui.state.FakeAccountSettingsService
import org.yapyap.gui.state.memoryPrefs
import org.yapyap.gui.state.roomKey
import org.yapyap.orchestrator.runtime.settings.AccountSettings
import org.yapyap.orchestrator.runtime.settings.AccountSettingsRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.SpaceRailEntry as AccountRailEntry

class SettingsTakeoverTest {
    private val hidden = RoomId(Uuid.random())
    private val muted = RoomId(Uuid.random())
    private val pinned = RoomId(Uuid.random())
    private val spaces = List(2) { SpaceId(RoomId(Uuid.random())) }

    private val old = UiPreferences(
        hiddenRooms = listOf(roomKey(hidden)),
        mutedRooms = listOf(roomKey(muted), "not a room"),
        pinnedRooms = listOf(roomKey(pinned)),
        spaceRail = SpaceRail(
            listOf(SpaceRailEntry.Folder("f", spaces.map { roomKey(it.roomId) }, expanded = true, name = "Work")),
        ),
        friendRequestCooldownDays = 7,
        seenFriendRequests = mapOf("alice" to 100L),
        drafts = mapOf("room" to "hello"),
    )

    @Test
    fun run_oldPreferences_areGivenToTheCoreAndCleared() = runTest {
        val service = FakeAccountSettingsService()
        val prefs = memoryPrefs(backgroundScope).also { it.update { old } }

        assertTrue(SettingsTakeover(service, prefs).run())

        val expected = AccountSettings(
            hiddenRooms = setOf(hidden),
            mutedRooms = setOf(muted),
            pinnedRooms = setOf(pinned),
            spaceRail = listOf(AccountRailEntry.Folder("f", spaces, "Work", null)),
            friendRequestCooldownDays = 7,
            seenFriendRequests = mapOf(AccountId("alice") to Instant.fromEpochMilliseconds(100)),
        )
        assertEquals(listOf(expected), service.takenOver)
        assertNull(prefs.prefs.value.oldAccountSettings())
        assertEquals(UiPreferences(openFolders = listOf("f"), drafts = old.drafts), prefs.prefs.value)
        assertTrue(SettingsTakeover(service, prefs).run())
        assertEquals(1, service.takenOver.size)
    }

    @Test
    fun run_coreNotReady_keepsThePreferencesForTheNextTry() = runTest {
        val service = FakeAccountSettingsService().apply { refusal = AccountSettingsRefusal.NOT_READY }
        val prefs = memoryPrefs(backgroundScope).also { it.update { old } }
        val takeover = SettingsTakeover(service, prefs)

        assertFalse(takeover.run())
        assertEquals(old, prefs.prefs.value)

        service.refusal = null
        assertTrue(takeover.run())
        assertEquals(setOf(muted), service.now.mutedRooms)
    }

    @Test
    fun run_nothingEverSet_asksTheCoreNothing() = runTest {
        val service = FakeAccountSettingsService()

        assertTrue(SettingsTakeover(service, memoryPrefs(backgroundScope)).run())

        assertEquals(emptyList(), service.takenOver)
    }
}
