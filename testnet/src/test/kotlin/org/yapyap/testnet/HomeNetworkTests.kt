package org.yapyap.testnet

import org.junit.AfterClass
import org.junit.Before
import org.junit.BeforeClass
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Devices behind routers, and devices that change networks. Messages go over Tor and need nothing from a router; a call
 * needs a direct connection, or a TURN server where no direct one can form.
 */
class HomeNetworkTests {

    /** Alice and Bob are at home, each behind an ordinary router, and in no call; no TURN server runs. */
    @Before
    fun setUp() {
        move(alice, aliceHome)
        move(bob, bobHome)
        inCall.forEach { it.command("hang-up") }
        bob.limitReceiving()
        sandbox.stopTurn()
        awaitMessage(alice, bob, "before the test ${System.nanoTime()}")
        awaitMessage(bob, alice, "before the test ${System.nanoTime()}")
    }

    @Test
    fun bothBehindOrdinaryRouters_callConnectsDirectly() {
        // Without a TURN server (setUp) a connection has no other path than the direct one.
        call()
        awaitSound()
    }

    @Test
    fun bothBehindSymmetricRouters_messagesArriveAndACallNeedsTheTurnServer() {
        move(alice, aliceMobile)
        move(bob, bobMobile)
        awaitMessage(alice, bob, "over Tor")
        await("Alice's device seeing its router", 2.minutes) { alice.command("direct-links") == "RESTRICTED" }

        call()
        Thread.sleep(NO_CONNECTION.inWholeMilliseconds)
        assertTrue(
            inCall.none { device -> device.peersInCall().any { it.connected } },
            "connected without a TURN server"
        )

        carol.command("host-turn", sandbox.turn(), "testnet", "testnet")
        awaitSound()
        shareWithinBobsLimit()
    }

    @Test
    fun deviceMovesToAnotherNetworkDuringACall_soundAndPictureComeBack() {
        call()
        awaitSound()
        shareWithinBobsLimit()

        move(bob, cafe)
        awaitSound()
        awaitLimitedPicture()
        awaitMessage(alice, bob, "to the cafe")
        awaitMessage(bob, alice, "from the cafe")
    }

    @Test
    fun deviceIsOfflineForAWhile_messagesOfBothSidesArriveAfterwards() {
        sandbox.disconnect(bob)
        location.remove(bob)
        alice.send(BOB, "while bob is offline")
        bob.send(ALICE, "written offline")
        Thread.sleep(OFFLINE.inWholeMilliseconds)

        move(bob, bobHome)
        await("both messages", RECONNECTED) {
            bob.has(ALICE, "while bob is offline") && alice.has(BOB, "written offline")
        }
    }

    private fun call() {
        alice.command("call", BOB)
        bob.command("call", ALICE)
    }

    /** Alice shares her screen, and Bob, who takes less, gets it smaller. */
    private fun shareWithinBobsLimit() {
        bob.limitReceiving(height = 360, frameRate = 5)
        alice.share(720, 30)
        sandbox.watch(bob, alice)
        awaitLimitedPicture()
    }

    private fun awaitLimitedPicture() = sandbox.awaitPicture(bob, alice, 360, 2.0..6.0)

    private fun awaitSound() = sandbox.awaitSoundBothWays(alice, bob, RECONNECTED)

    private fun awaitMessage(from: Desktop, to: Desktop, text: String) {
        from.send("@${to.name}", text)
        val took = await("'$text' at ${to.name}", RECONNECTED) { to.has("@${from.name}", text) }
        sandbox.note("'$text' reached ${to.name} after $took")
    }

    companion object {
        private const val ALICE = "@alice"
        private const val BOB = "@bob"

        /** Longer than a direct connection takes where one can form. */
        private val NO_CONNECTION = 30.seconds
        private val OFFLINE = 60.seconds
        private val RECONNECTED = 3.minutes

        private lateinit var sandbox: Sandbox
        private lateinit var aliceHome: Home
        private lateinit var bobHome: Home
        private lateinit var cafe: Home
        private lateinit var aliceMobile: Home
        private lateinit var bobMobile: Home
        private lateinit var alice: Desktop
        private lateinit var bob: Desktop
        private lateinit var carol: Desktop
        private val inCall get() = listOf(alice, bob)
        private val location = HashMap<Desktop, Home>()

        private fun move(device: Desktop, home: Home) {
            if (location[device] == home) return
            sandbox.note("${device.name} moves to ${home.network.substringAfterLast("-home-")}")
            sandbox.disconnect(device)
            sandbox.connect(device, home)
            location[device] = home
        }

        @BeforeClass
        @JvmStatic
        fun startSandbox() {
            sandbox = Sandbox("home-networks")
            sandbox.stun()
            aliceHome = sandbox.home("alice")
            bobHome = sandbox.home("bob")
            cafe = sandbox.home("cafe")
            aliceMobile = sandbox.home("alice-mobile", symmetric = true)
            bobMobile = sandbox.home("bob-mobile", symmetric = true)
            // On the internet with an address of its own; founds the network and offers the TURN server.
            carol = sandbox.desktop("carol")
            inParallel(
                { alice = sandbox.desktop("alice", sponsor = carol, home = aliceHome) },
                { bob = sandbox.desktop("bob", sponsor = carol, home = bobHome) },
            )
            location += mapOf(alice to aliceHome, bob to bobHome)
            sandbox.befriend(alice, bob)
        }

        @AfterClass
        @JvmStatic
        fun stopSandbox() {
            if (::sandbox.isInitialized) sandbox.close()
        }
    }
}
