package org.yapyap.testnet

import org.junit.AfterClass
import org.junit.Before
import org.junit.BeforeClass
import org.yapyap.testnet.BigFileNetwork.Companion.BIG_BYTES
import org.yapyap.testnet.BigFileNetwork.Companion.HUGE_BYTES
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Files that are pulled over WebRTC: the pull waits for the user above the automatic limit, and for a holder that is
 * away or cannot be connected to, and says so when the disk is full. Interruptions are in [PullInterruptedTests].
 */
class BigFileTests {

    @Before
    fun setUp() {
        listOf(network.alice, network.bob).filterNot { it.isOn }.forEach { it.start() }
        network.move(network.alice, network.aliceHome)
        network.move(network.bob, network.bobHome)
        network.alice.awaitOnline()
        network.bob.awaitOnline()
    }

    @Test
    fun fileAboveTheAutomaticLimit_waitsForTheUserAndThenArrives() {
        val file = network.send(HUGE_BYTES)
        Thread.sleep(NOTHING_HAPPENS.inWholeMilliseconds)
        assertEquals("NotDownloaded", network.bob.file(file.id).state)

        network.bob.command("download", file.id)
        network.awaitAt(network.bob, file)
        network.clean(file)
    }

    @Test
    fun aliceIsAway_thePullWaitsAndStartsWhenSheIsBack() {
        val file = network.send(HUGE_BYTES)
        network.alice.close()
        network.bob.command("download", file.id)
        Thread.sleep(AWAY.inWholeMilliseconds)
        assertEquals("Requesting", network.bob.file(file.id).state)
        network.alice.start()
        network.awaitAt(network.bob, file)
        network.clean(file)
    }

    @Test
    fun noDirectConnectionIsPossible_thePullWaitsForOne() {
        network.move(network.alice, network.sandbox.home("alice-mobile", symmetric = true))
        network.move(network.bob, network.sandbox.home("bob-mobile", symmetric = true))
        val file = network.send(BIG_BYTES)
        Thread.sleep(AWAY.inWholeMilliseconds)
        assertEquals("Requesting", network.bob.file(file.id).state)
        network.move(network.bob, network.bobHome)
        network.move(network.alice, network.aliceHome)
        network.awaitAt(network.bob, file)
        network.clean(file)
    }

    @Test
    fun diskIsFull_isSaidAndTheUserCanTryAgain() {
        val carol = network.sandbox.desktop("carol", sponsor = network.alice, diskMegabytes = 300)
        network.sandbox.shareRoom("small disk", network.alice, carol)
        val filler = "/device/data/filler"

        podman("exec", carol.container, "fallocate", "-l", "180M", filler)
        val tooBig = network.send(BIG_BYTES, "small disk", carol)
        await("carol saying that her disk is full", 5.minutes) { carol.file(tooBig.id).state == "NoSpace" }
        carol.removeFile(filler)
        carol.command("download", tooBig.id)
        network.awaitAt(carol, tooBig)
        carol.command("delete-file", tooBig.id)
        network.clean(tooBig)

        val halfWay = network.send(BIG_BYTES, "small disk", carol)
        await("a part at carol", 5.minutes) { (carol.file(halfWay.id).receivedBytes ?: 0) > 0 }
        // Takes all that is left; it says so and fails.
        runCatching { podman("exec", carol.container, "sh", "-c", "cat /dev/zero > $filler") }
        // With not one byte left the app cannot even note that; it has to go on once there is room again.
        Thread.sleep(DISK_FULL.inWholeMilliseconds)
        assertFalse(carol.file(halfWay.id).isHere)
        carol.removeFile(filler)
        carol.command("download", halfWay.id)
        network.awaitAt(carol, halfWay)
        network.clean(halfWay)
    }

    companion object {
        private val NOTHING_HAPPENS = 20.seconds
        private val AWAY = 2.minutes
        private val DISK_FULL = 1.minutes

        private lateinit var network: BigFileNetwork

        @BeforeClass
        @JvmStatic
        fun startNetwork() {
            network = BigFileNetwork("big-files")
        }

        @AfterClass
        @JvmStatic
        fun stopNetwork() {
            if (::network.isInitialized) network.close()
        }
    }
}
