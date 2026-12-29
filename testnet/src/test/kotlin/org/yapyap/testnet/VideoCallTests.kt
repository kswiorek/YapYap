package org.yapyap.testnet

import org.junit.AfterClass
import org.junit.Before
import org.junit.BeforeClass
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Shared screens in a call, and what a call costs: everybody sets what they send and take, and a picture follows the lower of the two sides
 * (docs/modules/av/design.md §9.4).
 */
class VideoCallTests {

    @Before
    fun setUp() {
        network.reset()
        network.everyone.forEach {
            it.limitReceiving()
            it.limitSending(null)
            it.limitVoices(null)
        }
        network.callEverybody()
    }

    @Test
    fun viewerWithALimit_getsASmallerPictureAndTheOthersKeepTheirs() {
        carol.limitReceiving(height = 360, frameRate = 5)
        alice.share(720, 30)
        sandbox.watch(bob, alice)
        sandbox.watch(carol, alice)

        sandbox.awaitPicture(carol, alice, 360, LOW)
        sandbox.awaitPicture(bob, alice, 720, HIGH)

        // Changed while it is shown: lifted, and set again to something else.
        carol.limitReceiving()
        sandbox.awaitPicture(carol, alice, 720, HIGH)
        carol.limitReceiving(height = 480, frameRate = 10)
        sandbox.awaitPicture(carol, alice, 480, 6.0..11.5)
        sandbox.awaitPicture(bob, alice, 720, HIGH)
    }

    @Test
    fun viewerWhoTakesMoreThanIsSent_getsWhatIsSent() {
        bob.limitReceiving(height = 1440, frameRate = 60)
        alice.share(360, 5)
        sandbox.watch(bob, alice)

        sandbox.awaitPicture(bob, alice, 360, LOW)
    }

    @Test
    fun viewersDataLimit_holdsForAllTheyWatchTogether() {
        carol.limitReceiving(kilobits = 400)
        alice.share(720, 30, wild = true)
        sandbox.watch(carol, alice)
        sandbox.watch(bob, alice)
        awaitArriving(carol, alice)
        awaitArriving(bob, alice)
        settle()
        val one = carol.traffic(MEASURED)
        val unlimited = bob.traffic(MEASURED)

        bob.share(720, 30, wild = true)
        sandbox.watch(carol, bob)
        awaitArriving(carol, bob)
        settle()
        val two = carol.traffic(MEASURED)

        sandbox.note("carol receives $one of one screen and $two of two, bob without a limit $unlimited")
        assertTrue(one.received in 200..400 + AROUND, "one screen: $one")
        assertTrue(two.received in 200..400 + AROUND, "two screens: $two")
        assertTrue(unlimited.received > 1_000, "without a limit: $unlimited")
    }

    @Test
    fun sendersDataLimit_isSplitBetweenViewersAndAppliesWhileSharing() {
        alice.share(720, 30, wild = true)
        sandbox.watch(bob, alice)
        sandbox.watch(carol, alice)
        awaitArriving(bob, alice)
        awaitArriving(carol, alice)
        settle()
        val before = alice.traffic(MEASURED)

        alice.limitSending(400)
        settle()
        val limited = alice.traffic(MEASURED)
        val shares = listOf(bob, carol).map { it.traffic(MEASURED) }

        sandbox.note("alice sends $before, then $limited, which arrives as $shares")
        assertTrue(before.sent > 1_500, "without a limit: $before")
        assertTrue(limited.sent in 200..400 + AROUND, "limited: $limited")
        shares.forEach { assertTrue(it.received in 100..200 + AROUND, "a viewer's share: $shares") }
    }

    @Test
    fun screenSharedAgain_andWatchedAgain_keepsTheLimit() {
        carol.limitReceiving(height = 360, frameRate = 5)
        alice.share(720, 30)
        sandbox.watch(carol, alice)
        sandbox.awaitPicture(carol, alice, 360, LOW)

        alice.command("unshare")
        await("carol knowing that alice stopped", 20.seconds) { carol.command("sharing").isEmpty() }
        alice.share(720, 30)
        sandbox.watch(carol, alice)
        sandbox.awaitPicture(carol, alice, 360, LOW)

        carol.command("stop-watching", "alice")
        await("no picture at carol", 20.seconds) { carol.picture("alice") == null }
        sandbox.watch(carol, alice)
        sandbox.awaitPicture(carol, alice, 360, LOW)
    }

    @Test
    fun viewerWhoseAppCrashed_getsTheirLimitAgain() {
        carol.limitReceiving(height = 360, frameRate = 5)
        alice.share(720, 30)
        sandbox.watch(bob, alice)
        sandbox.watch(carol, alice)
        sandbox.awaitPicture(carol, alice, 360, LOW)

        carol.crash()
        carol.start()
        carol.awaitOnline()
        carol.limitReceiving(height = 480, frameRate = 5)
        carol.command("call", CallNetwork.GROUP)
        sandbox.watch(carol, alice)

        sandbox.awaitPicture(carol, alice, 480, LOW)
        sandbox.awaitPicture(bob, alice, 720, HIGH)
    }

    @Test
    fun sharerWhoseAppCrashed_sendsWithinTheLimitsAgain() {
        carol.limitReceiving(height = 360, frameRate = 5)
        alice.share(720, 30)
        sandbox.watch(carol, alice)
        sandbox.awaitPicture(carol, alice, 360, LOW)

        alice.crash()
        await("alice gone from the call", 1.minutes + 30.seconds) { carol.peersInCall().none { it.account == "alice" } }
        alice.start()
        alice.awaitOnline()
        alice.command("call", CallNetwork.GROUP)
        alice.share(720, 30)
        sandbox.watch(carol, alice)

        sandbox.awaitPicture(carol, alice, 360, LOW)
    }

    @Test
    fun shortInterruption_theLimitedPictureComesBackByItself() {
        carol.limitReceiving(height = 360, frameRate = 5)
        alice.share(720, 30)
        sandbox.watch(carol, alice)
        sandbox.awaitPicture(carol, alice, 360, LOW)

        carol.freeze()
        Thread.sleep(10_000)
        carol.unfreeze()

        sandbox.awaitPicture(carol, alice, 360, LOW)
    }

    @Test
    fun mutedMicrophones_costAlmostNothing() {
        settle()
        val talking = alice.traffic(MEASURED)
        network.everyone.forEach { it.command("mute", "true") }
        settle()
        val muted = alice.traffic(MEASURED)
        network.everyone.forEach { it.command("mute", "false") }

        sandbox.note("alice receives and sends $talking with everybody talking, $muted with everybody muted")
        assertTrue(muted.received < talking.received / 2 && muted.sent < talking.sent / 2, "$talking, muted $muted")
        network.awaitHearing(alice, "bob", "carol")
    }

    @Test
    fun voiceLimit_setInTheCall_savesDataBothWaysAndEverybodyIsStillHeard() {
        settle()
        val full = alice.traffic(MEASURED)
        alice.limitVoices(8)
        settle()
        val limited = alice.traffic(MEASURED)
        network.awaitHearing(alice, "bob", "carol")
        network.awaitHearing(bob, "alice", "carol")

        alice.limitVoices(null)
        settle()
        val lifted = alice.traffic(MEASURED)

        sandbox.note("alice receives and sends $full, with voices held to 8 kbit/s $limited, and $lifted without again")
        // Only alice asked for less, so what she receives shows that the others keep to it.
        assertTrue(limited.received < full.received * 2 / 3 && limited.sent < full.sent * 2 / 3, "$full, limited $limited")
        assertTrue(lifted.received > limited.received * 3 / 2 && lifted.sent > limited.sent * 3 / 2, "$limited, lifted $lifted")
    }

    @Test
    fun screenThatStandsStill_costsAlmostNothingAndIsStillThereForANewViewer() {
        network.everyone.forEach { it.command("mute", "true") }
        alice.share(720, 30)
        sandbox.watch(bob, alice)
        sandbox.awaitPicture(bob, alice, 720, HIGH)
        settle()
        val moving = alice.traffic(MEASURED)

        alice.command("stand-still", "true")
        // It is sent for 30 seconds more, in which it gets sharp.
        Thread.sleep(40_000)
        val still = alice.traffic(MEASURED)
        sandbox.watch(carol, alice)
        awaitArriving(carol, alice)

        alice.command("stand-still", "false")
        sandbox.awaitPicture(bob, alice, 720, HIGH)
        sandbox.awaitPicture(carol, alice, 720, HIGH)
        network.everyone.forEach { it.command("mute", "false") }

        sandbox.note("alice sends $moving while her screen moves, $still while it stands still")
        assertTrue(still.sent < 60 && still.sent < moving.sent / 4, "moving $moving, still $still")
    }

    private fun awaitArriving(viewer: Desktop, sharer: Desktop) {
        await("${sharer.name}'s screen at ${viewer.name}", 1.minutes) { viewer.picture(sharer.name) != null }
    }

    /** Gives the encoders and the bandwidth estimate time to get where they are going. */
    private fun settle() = Thread.sleep(10_000)

    companion object {
        /** The frames a second of a limit of 5, and of a share of 30 that this computer may not quite hold. */
        private val LOW = 2.0..6.0
        private val HIGH = 12.0..33.0

        private val MEASURED = 15.seconds

        /** The kilobits a second a call has beside its video: two voices, the headers, repairs and Tor. */
        private const val AROUND = 250

        private lateinit var network: CallNetwork
        private val sandbox get() = network.sandbox
        private val alice get() = network.alice
        private val bob get() = network.bob
        private val carol get() = network.carol

        @BeforeClass
        @JvmStatic
        fun startNetwork() {
            network = CallNetwork("video-calls")
        }

        @AfterClass
        @JvmStatic
        fun stopNetwork() {
            if (::network.isInitialized) network.close()
        }
    }
}
