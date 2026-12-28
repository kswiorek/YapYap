package org.yapyap.testnet

import org.junit.AfterClass
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * Calls of Bob's older version with the newer one of Alice and Carol (docs/modules/av/design.md §4.1). Needs
 * `-PolderVersion=v0.4.2-beta2`; kswiorek/YapYap#75 removes this once everybody has updated.
 */
class OlderVersionTests {

    @Before
    fun setUp() {
        network.reset()
        listOf(alice, carol).forEach { it.limitReceiving() }
    }

    @Test
    fun directCall_ringsAndCarriesSoundBothWays() {
        alice.command("call", "@bob")
        await("bob ringing", 15.seconds) { bob.command("ringing") == "@alice" }
        bob.command("call", "@alice")
        network.awaitHearing(alice, "bob")
        network.awaitHearing(bob, "alice")

        bob.command("hang-up")
        await("alice alone in the call", 15.seconds) { alice.peersInCall().isEmpty() }
    }

    @Test
    fun newerSharesItsScreen_theOlderGetsAllAndTheNewerItsLimit() {
        carol.limitReceiving(height = 360, frameRate = 5)
        network.callEverybody()
        alice.share(720, 30)
        sandbox.watch(bob, alice)
        sandbox.watch(carol, alice)

        sandbox.awaitPicture(bob, alice, 720, 12.0..33.0)
        sandbox.awaitPicture(carol, alice, 360, 2.0..6.0)
        assertNothingRefused()
    }

    @Test
    fun olderSharesItsScreen_viewersWithALimitStillSeeIt() {
        carol.limitReceiving(height = 360, frameRate = 5)
        network.callEverybody()
        bob.share(720, 30)
        sandbox.watch(alice, bob)
        sandbox.watch(carol, bob)

        sandbox.awaitPicture(alice, bob, 720, 12.0..33.0)
        sandbox.awaitPicture(carol, bob, 720, 12.0..33.0)

        // Everybody stays in the call beyond the time a presence lasts (2.5 times its 15 seconds).
        Thread.sleep(45_000)
        sandbox.awaitPicture(carol, bob, 720, 12.0..33.0)
        for (device in network.everyone) assertEquals(2, device.peersInCall().size, device.name)
        assertNothingRefused()
    }

    /** No device got a packet that it could not read. */
    private fun assertNothingRefused() {
        for (device in network.everyone) {
            assertEquals(emptyList(), device.logLines("Failed to decode system header"), device.name)
        }
    }

    companion object {
        private lateinit var network: CallNetwork
        private val sandbox get() = network.sandbox
        private val alice get() = network.alice
        private val bob get() = network.bob
        private val carol get() = network.carol

        @BeforeClass
        @JvmStatic
        fun startNetwork() {
            assumeTrue("Needs -PolderVersion", System.getProperty("testnet.olderVersion") != null)
            network = CallNetwork("older-version", bobIsOlder = true)
        }

        @AfterClass
        @JvmStatic
        fun stopNetwork() {
            if (::network.isInitialized) network.close()
        }
    }
}
