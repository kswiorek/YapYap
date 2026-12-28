package org.yapyap.testnet

import org.junit.AfterClass
import org.junit.Before
import org.junit.BeforeClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Calls between desktops that reach each other directly. */
class CallTests {

    @Before
    fun setUp() = network.reset()

    @Test
    fun directCall_ringsAndCarriesSoundBothWaysUntilHungUp() {
        alice.command("call", "@bob")
        await("bob ringing", 15.seconds) { bob.command("ringing") == "@alice" }
        assertEquals("", carol.command("ringing"))

        bob.command("call", "@alice")
        network.awaitHearing(alice, "bob")
        network.awaitHearing(bob, "alice")
        assertEquals("", bob.command("ringing"))

        alice.command("hang-up")
        await("bob alone in the call", 15.seconds) { bob.peersInCall().isEmpty() }
    }

    @Test
    fun groupCall_everybodyHearsEverybody() {
        network.callEverybody()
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
        network.awaitHearing(alice, "bob")
    }

    @Test
    fun unansweredCall_ringsAndThenStops() {
        alice.command("call", "@bob")
        await("bob ringing", 15.seconds) { bob.command("ringing") == "@alice" }

        // callRingWindow is 90 seconds.
        await("bob quiet", 105.seconds) { bob.command("ringing").isEmpty() }
    }

    @Test
    fun mutedMicrophone_isSilentAtTheOthersUntilUnmuted() {
        alice.command("call", "@bob")
        bob.command("call", "@alice")
        network.awaitHearing(alice, "bob")

        bob.command("mute", "true")
        await("silence from bob", 10.seconds) { !alice.peersInCall().single().audible }

        bob.command("mute", "false")
        network.awaitHearing(alice, "bob")
    }

    @Test
    fun oneAppCrashes_theOthersTalkOnAndItCanComeBack() {
        everyone.forEach { it.command("call", CallNetwork.GROUP) }
        network.awaitHearing(alice, "bob", "carol")

        bob.crash()
        await("bob gone from the call", 1.minutes + 30.seconds) {
            alice.peersInCall().map { it.account } == listOf("carol")
        }
        network.awaitHearing(alice, "carol")

        bob.start()
        bob.awaitOnline()
        bob.command("call", CallNetwork.GROUP)
        network.awaitHearing(alice, "bob", "carol")
        network.awaitHearing(bob, "alice", "carol")
    }

    @Test
    fun shortInterruption_soundComesBackByItself() {
        alice.command("call", "@bob")
        bob.command("call", "@alice")
        network.awaitHearing(alice, "bob")

        bob.freeze()
        Thread.sleep(10_000)
        bob.unfreeze()

        sandbox.awaitSoundBothWays(alice, bob, 1.minutes)
    }

    companion object {
        private lateinit var network: CallNetwork
        private val sandbox get() = network.sandbox
        private val alice get() = network.alice
        private val bob get() = network.bob
        private val carol get() = network.carol
        private val everyone get() = network.everyone

        @BeforeClass
        @JvmStatic
        fun startNetwork() {
            network = CallNetwork("calls")
        }

        @AfterClass
        @JvmStatic
        fun stopNetwork() {
            if (::network.isInitialized) network.close()
        }
    }
}
