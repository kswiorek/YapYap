package org.yapyap.testnet

import org.junit.AfterClass
import org.junit.Before
import org.junit.BeforeClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Calls between desktops that reach each other directly. Every microphone hears a steady tone, so whoever is in a call
 * arrives at the others with a level above silence.
 */
class CallTests {

    /** Everybody is on and in no call, and nothing rings. */
    @Before
    fun setUp() {
        everyone.filterNot { it.isOn }.forEach { it.start() }
        everyone.forEach { it.awaitOnline() }
        everyone.forEach {
            it.command("mute", "false")
            it.command("hang-up")
        }
        await("no call left", 1.minutes) {
            everyone.all {
                it.command("ringing").isEmpty() && it.peersInCall().isEmpty()
            }
        }
    }

    @Test
    fun directCall_ringsAndCarriesSoundBothWaysUntilHungUp() {
        alice.command("call", "@bob")
        await("bob ringing", 15.seconds) { bob.command("ringing") == "@alice" }
        assertEquals("", carol.command("ringing"))

        bob.command("call", "@alice")
        awaitHearing(alice, "bob")
        awaitHearing(bob, "alice")
        assertEquals("", bob.command("ringing"))

        alice.command("hang-up")
        await("bob alone in the call", 15.seconds) { bob.peersInCall().isEmpty() }
    }

    @Test
    fun groupCall_everybodyHearsEverybody() {
        everyone.forEach { it.command("call", GROUP) }

        for (listener in everyone) awaitHearing(listener, *(everyone - listener).map { it.name }.toTypedArray())
    }

    @Test
    fun declinedCall_stopsRingingThereAndTheCallGoesOn() {
        alice.command("call", "@bob")
        await("bob ringing", 15.seconds) { bob.command("ringing") == "@alice" }

        bob.command("decline", "@alice")
        assertEquals("", bob.command("ringing"))
        // It stays quiet, and Bob can still join.
        Thread.sleep(5_000)
        assertEquals("", bob.command("ringing"))
        bob.command("call", "@alice")
        awaitHearing(alice, "bob")
    }

    @Test
    fun unansweredCall_ringsAndThenStops() {
        alice.command("call", "@bob")
        await("bob ringing", 15.seconds) { bob.command("ringing") == "@alice" }

        // callRingWindow is 45 seconds.
        await("bob quiet", 60.seconds) { bob.command("ringing").isEmpty() }
    }

    @Test
    fun mutedMicrophone_isSilentAtTheOthersUntilUnmuted() {
        alice.command("call", "@bob")
        bob.command("call", "@alice")
        awaitHearing(alice, "bob")

        bob.command("mute", "true")
        await("silence from bob", 10.seconds) { !alice.peersInCall().single().audible }

        bob.command("mute", "false")
        awaitHearing(alice, "bob")
    }

    @Test
    fun oneAppCrashes_theOthersTalkOnAndItCanComeBack() {
        everyone.forEach { it.command("call", GROUP) }
        awaitHearing(alice, "bob", "carol")

        bob.crash()
        await("bob gone from the call", 1.minutes + 30.seconds) {
            alice.peersInCall().map { it.account } == listOf("carol")
        }
        awaitHearing(alice, "carol")

        bob.start()
        bob.awaitOnline()
        bob.command("call", GROUP)
        awaitHearing(alice, "bob", "carol")
        awaitHearing(bob, "alice", "carol")
    }

    @Test
    fun shortInterruption_soundComesBackByItself() {
        alice.command("call", "@bob")
        bob.command("call", "@alice")
        awaitHearing(alice, "bob")

        bob.freeze()
        Thread.sleep(10_000)
        bob.unfreeze()

        sandbox.awaitSoundBothWays(alice, bob, 1.minutes)
    }

    private fun awaitHearing(listener: Desktop, vararg speakers: String) {
        val took = await("${listener.name} hearing ${speakers.joinToString()}", 1.minutes) {
            listener.peersInCall().filter { it.audible }.map { it.account }.containsAll(speakers.toList())
        }
        sandbox.note("${listener.name} hears ${speakers.joinToString()} after $took")
    }

    companion object {
        private const val GROUP = "group"

        private lateinit var sandbox: Sandbox
        private lateinit var alice: Desktop
        private lateinit var bob: Desktop
        private lateinit var carol: Desktop
        private val everyone get() = listOf(alice, bob, carol)

        @BeforeClass
        @JvmStatic
        fun startSandbox() {
            sandbox = Sandbox("calls")
            alice = sandbox.desktop("alice")
            inParallel(
                { bob = sandbox.desktop("bob", sponsor = alice) },
                { carol = sandbox.desktop("carol", sponsor = alice) },
            )
            await("everybody knowing everybody", 2.minutes) {
                everyone.all { device -> device.command("accounts").lines().size == everyone.size }
            }
            sandbox.befriend(alice, bob)
            alice.command("create-room", GROUP, "bob", "carol")
            await("the room at everybody", 2.minutes) { everyone.all { GROUP in it.command("rooms").lines() } }
        }

        @AfterClass
        @JvmStatic
        fun stopSandbox() {
            if (::sandbox.isInitialized) sandbox.close()
        }
    }
}
