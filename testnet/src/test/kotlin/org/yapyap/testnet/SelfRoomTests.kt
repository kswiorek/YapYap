package org.yapyap.testnet

import org.junit.After
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/**
 * What an account keeps for itself reaches all its devices: Alice archives and mutes rooms and writes a note while her
 * second desktop is off. Later that one, with the first gone, adds a third, which has everything too.
 */
class SelfRoomTests {
    private val sandbox = Sandbox("self-room")

    @After
    fun tearDown() = sandbox.close()

    @Test
    fun settingsAndNotes_writtenWhileADeviceIsOff_reachItAndADeviceAddedLater() {
        val alice = sandbox.desktop("alice")
        val bob = sandbox.desktop("bob", sponsor = alice)
        sandbox.befriend(alice, bob)
        alice.command("create-room", "club", "bob")
        val alice2 = sandbox.secondDevice("alice-2", owner = alice)
        await("the room on the second desktop", 3.minutes) { "club" in alice2.command("rooms").lines() }

        sandbox.note("alice-2 goes off; alice archives club, mutes bob and writes a note")
        alice2.close()
        alice.command("archive", "club")
        alice.command("mute-room", "@bob")
        alice.send("@alice", "milk and bread")

        sandbox.note("alice-2 comes back")
        alice2.start()
        alice2.awaitOnline()
        awaitAll(alice2)

        sandbox.note("alice goes off; alice-2 adds alice-3")
        alice.close()
        val alice3 = sandbox.secondDevice("alice-3", owner = alice2)
        awaitAll(alice3)

        sandbox.note("alice-3 brings club back")
        alice3.command("unarchive", "club")
        await("club back on alice-2", 2.minutes) { alice2.command("archived").isEmpty() }
    }

    private fun awaitAll(desktop: Desktop) = await("the settings and the note on ${desktop.name}", 5.minutes) {
        desktop.command("archived") == "club" && desktop.command("muted") == "@bob" &&
                desktop.has("@alice", "milk and bread")
    }
}
