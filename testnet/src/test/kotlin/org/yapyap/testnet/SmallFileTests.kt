package org.yapyap.testnet

import org.junit.AfterClass
import org.junit.Before
import org.junit.BeforeClass
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Files small enough to be pushed (`smallFileMaxBytes`), and so to go through a relay: with the recipient or the sender
 * away, with a device dying on the way, and for a device that joins later.
 */
class SmallFileTests {

    @Before
    fun setUp() {
        listOf(alice, bob, relay).filterNot { it.isOn }.forEach { it.start() }
        alice.awaitOnline()
        bob.awaitOnline()
        relay.awaitOnline()
    }

    @Test
    fun bobIsAwayAndAliceClosesAfterSending_bobGetsTheFileFromTheRelay() = getsTheFileFromTheRelay {}

    /** The relay gets the file about ten seconds after the send (`relayBackupAfter`), and dies around then. */
    @Test
    fun relayDiesWhileItTakesTheFile_bobStillGetsItFromTheRelay() = getsTheFileFromTheRelay {
        Thread.sleep(Random.nextLong(8_000, 14_000))
        relay.crash()
        sandbox.note("the relay dies")
        Thread.sleep(DEAD.inWholeMilliseconds)
        relay.start()
    }

    private fun getsTheFileFromTheRelay(afterSending: () -> Unit) {
        bob.close()
        val file = send("for the relay")
        afterSending()
        Thread.sleep(HAND_OVER.inWholeMilliseconds)
        alice.close()
        sandbox.note("alice is gone, bob comes back")
        bob.start()
        bob.awaitRunning()
        awaitAt(bob, file)
    }

    /** One test, so that one sandbox serves every device and moment, and the result shows which of them fail. */
    @Test
    fun deviceDiesWhileAFileIsOnItsWay_bobGetsTheFile() {
        val failures = listOf(bob, alice).flatMap { device ->
            MOMENTS.mapNotNull { moment ->
                val round = "${device.name} dies after $moment"
                val file = send(round)
                Thread.sleep(moment.inWholeMilliseconds)
                device.crash()
                sandbox.note(round)
                Thread.sleep(DEAD.inWholeMilliseconds)
                device.start()
                runCatching {
                    alice.awaitRunning()
                    bob.awaitRunning()
                    awaitAt(bob, file)
                }.exceptionOrNull()?.let { "$round: ${it.message}" }
            }
        }
        assertEquals(emptyList(), failures)
    }

    @Test
    fun bobAddsADesktopWhileAliceIsAway_itGetsTheOlderFileFromHisFirst() {
        val file = send("older than the desktop")
        awaitAt(bob, file)
        alice.close()
        awaitAt(sandbox.secondDevice("bob2", owner = bob), file)
    }

    private fun send(what: String): SentFile {
        val path = alice.makeFile("small-${System.nanoTime()}", FILE_BYTES)
        val file = SentFile(alice.sendFile(ROOM, path), alice.checksumAt(path))
        sandbox.note("alice sent a file: $what")
        return file
    }

    private fun awaitAt(device: Desktop, file: SentFile) {
        val took = await("the file at ${device.name}", ARRIVES) { device.file(file.id).isHere }
        assertEquals(file.checksum, device.checksum(file.id))
        sandbox.note("the file is at ${device.name} after $took")
    }

    private data class SentFile(val id: String, val checksum: String)

    companion object {
        private const val ROOM = "files"
        private const val FILE_BYTES = 9L * 1024 * 1024
        private val MOMENTS = listOf(Duration.ZERO, 1.seconds, 4.seconds)
        private val DEAD = 5.seconds

        /** For the relay to be tried (`relayBackupAfter`, 10 seconds) and to take the whole file. */
        private val HAND_OVER = 45.seconds

        /** Past the receiver's own request for a file that stopped arriving (`fileStallTimeout`, 10 minutes). */
        private val ARRIVES = 15.minutes

        private lateinit var sandbox: Sandbox
        private lateinit var alice: Desktop
        private lateinit var bob: Desktop
        private lateinit var relay: Relay

        @BeforeClass
        @JvmStatic
        fun startSandbox() {
            sandbox = Sandbox("small-files")
            alice = sandbox.desktop("alice")
            inParallel(
                { relay = sandbox.relay("relay", owner = alice) },
                { bob = sandbox.desktop("bob", sponsor = alice) },
            )
            sandbox.shareRoom(ROOM, alice, bob)
        }

        @AfterClass
        @JvmStatic
        fun stopSandbox() {
            if (::sandbox.isInitialized) sandbox.close()
        }
    }
}
