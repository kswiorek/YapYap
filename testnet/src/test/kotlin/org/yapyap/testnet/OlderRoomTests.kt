package org.yapyap.testnet

import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/**
 * Rooms between today's version and an older one, `-PolderVersion=v0.4.1`, which knows no self room. A direct chat and a
 * self room are written by whoever writes in them first, so every order of that is tried.
 */
class OlderRoomTests {
    private lateinit var sandbox: Sandbox

    @Before
    fun setUp() {
        assumeTrue("Needs -PolderVersion", System.getProperty("testnet.olderVersion") != null)
        sandbox = Sandbox("older-rooms")
    }

    @After
    fun tearDown() {
        if (::sandbox.isInitialized) sandbox.close()
    }

    @Test
    fun directChats_startedByEitherSideOrByBoth_showTheSameAtBoth() {
        val alice = sandbox.desktop("alice")
        val bob = sandbox.desktop("bob", sponsor = alice, older = true)
        val carol = sandbox.desktop("carol", sponsor = alice)
        val dave = sandbox.desktop("dave", sponsor = alice, older = true)
        sandbox.befriend(alice, bob)
        sandbox.befriend(carol, bob)
        sandbox.befriend(alice, dave)

        sandbox.note("the newer starts one chat, the older another")
        alice.send("@bob", "from the newer")
        bob.send("@carol", "from the older")
        awaitText(bob, "@alice", "from the newer")
        awaitText(carol, "@bob", "from the older")
        bob.send("@alice", "answer of the older")
        carol.send("@bob", "answer of the newer")
        awaitText(alice, "@bob", "answer of the older")
        awaitText(bob, "@carol", "answer of the newer")

        sandbox.note("alice and dave both start theirs while neither can reach the other")
        sandbox.disconnect(dave)
        dave.send("@alice", "dave's start")
        alice.send("@dave", "alice's start")
        sandbox.connect(dave, home = null)
        for ((device, chat) in listOf(alice to "@dave", dave to "@alice")) {
            awaitText(device, chat, "dave's start")
            awaitText(device, chat, "alice's start")
        }
        assertEquals(alice.messages("@dave"), dave.messages("@alice"))

        sandbox.note("a room of all four, made by the older")
        bob.command("create-room", "club", "alice", "carol", "dave")
        val everyone = listOf(alice, bob, carol, dave)
        everyone.forEach { device -> await("club at ${device.name}", 3.minutes) { "club" in device.command("rooms").lines() } }
        everyone.forEach { it.send("club", "${it.name} is here") }
        for (device in everyone) for (writer in everyone) awaitText(device, "club", "${writer.name} is here")
    }

    @Test
    fun oneAccountOnBothVersions_theOlderKeepsWorkingAndHasEverythingOnceUpdated() {
        val alice = sandbox.desktop("alice", older = true)
        val bob = sandbox.desktop("bob", sponsor = alice)
        sandbox.befriend(alice, bob)
        alice.command("create-room", "club", "bob")
        alice.send("club", "before the second desktop")
        val alice2 = sandbox.secondDevice("alice-2", owner = alice)
        await("club on the second desktop", 3.minutes) { "club" in alice2.command("rooms").lines() }

        sandbox.note("the newer desktop writes what the older knows nothing of")
        alice2.command("archive", "club")
        alice2.command("mute-room", "@bob")
        alice2.send("@alice", "milk and bread")

        sandbox.note("the older goes on")
        alice2.send("@bob", "from the second desktop")
        awaitText(alice, "@bob", "from the second desktop")
        alice.send("@bob", "from the first desktop")
        bob.send("club", "still going")
        awaitText(bob, "@alice", "from the first desktop")
        awaitText(alice, "club", "still going")

        sandbox.note("the older restarts and is updated")
        alice.close()
        alice.start()
        alice.awaitOnline()
        awaitText(alice, "club", "still going")
        sandbox.update(alice)
        await("the settings and the note after the update", 5.minutes) {
            alice.command("archived") == "club" && alice.command("muted") == "@bob" && alice.has("@alice", "milk and bread")
        }
        assertEquals(true, alice.has("club", "before the second desktop"))
        assertEquals(true, alice.has("@bob", "from the second desktop"))

        sandbox.note("the updated one writes for itself too")
        alice.send("@alice", "and butter")
        awaitText(alice2, "@alice", "and butter")
        alice.send("@bob", "updated")
        awaitText(bob, "@alice", "updated")
    }

    private fun awaitText(device: Desktop, room: String, text: String) {
        await("'$text' in $room at ${device.name}", ARRIVES) { device.has(room, text) }
    }

    private companion object {
        val ARRIVES = 3.minutes
    }
}
