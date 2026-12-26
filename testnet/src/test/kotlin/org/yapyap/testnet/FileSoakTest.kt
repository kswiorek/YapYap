package org.yapyap.testnet

import org.junit.Assume.assumeTrue
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Random files between random devices, with devices dying, sleeping, closing and losing their network meanwhile, for as
 * long as `-PsoakMinutes` says; skipped without it. Once every device is back, each has to get the file, with the bytes
 * that were sent. A failure is noted and the run goes on; the test fails at the end and lists them all. The seed in the
 * log and in `-PsoakSeed` repeats the choices, not the timing.
 *
 * Every [SESSION] starts over with a new network, so that one broken device does not spoil the whole run.
 */
class FileSoakTest {
    private val failures = mutableListOf<String>()
    private var rounds = 0

    @Test
    fun randomFilesAndFaults_everyDeviceGetsEveryFile() {
        val length = Integer.getInteger("testnet.soakMinutes", 0).minutes
        assumeTrue("no -PsoakMinutes", length > Duration.ZERO)
        val firstSeed = Integer.getInteger("testnet.soakSeed", Random.nextInt(1, 1_000_000))
        val start = TimeSource.Monotonic.markNow()
        var session = 0
        while (start.elapsedNow() < length) {
            val seed = firstSeed + session++
            println("===== session $session with seed $seed")
            try {
                Sandbox("soak-$session-seed-$seed").use { sandbox ->
                    val until = minOf(length - start.elapsedNow(), SESSION)
                    SoakSession(sandbox, Random(seed)).run(until)
                }
            } catch (e: Throwable) {
                failures += "session $session (seed $seed) ended early: ${e.message}"
            }
            println("===== so far $rounds rounds, ${failures.size} failures")
            failures.forEach { println("  $it") }
        }
        assertEquals(emptyList(), failures, "after $rounds rounds")
    }

    /** Alice has two desktops and a relay, Bob is behind a router, and Carol right on the internet. */
    private inner class SoakSession(private val sandbox: Sandbox, private val random: Random) {
        private val bobHome: Home
        private val alice: Desktop
        private lateinit var bob: Desktop
        private lateinit var carol: Desktop
        private lateinit var relay: Relay
        private val desktops: List<Desktop>

        init {
            sandbox.stun()
            bobHome = sandbox.home("bob")
            alice = sandbox.desktop("alice")
            inParallel(
                { relay = sandbox.relay("relay", owner = alice) },
                { bob = sandbox.desktop("bob", sponsor = alice, home = bobHome) },
                { carol = sandbox.desktop("carol", sponsor = alice) },
            )
            val alice2 = sandbox.secondDevice("alice2", owner = alice)
            desktops = listOf(alice, bob, carol, alice2)
            sandbox.shareRoom(ROOM, alice, bob, carol, alice2)
        }

        fun run(length: Duration) {
            val start = TimeSource.Monotonic.markNow()
            while (start.elapsedNow() < length) {
                rounds++
                round()
            }
        }

        private fun round() {
            val sender = desktops.random(random)
            val bytes = randomSize()
            val name = "round $rounds"
            val path = sender.makeFile("soak-$rounds", bytes)
            val checksum = sender.checksumAt(path)
            sandbox.note("$name: ${sender.name} sends $bytes bytes")
            val id = sender.sendFile(ROOM, path)
            if (bytes > AUTOMATIC_LIMIT) {
                // Asked for before the faults, so that these meet the pulls.
                (desktops - sender).forEach { receiver ->
                    await("$name's message at ${receiver.name}", 5.minutes) { receiver.knowsFile(ROOM, id) }
                    downloadIfNeeded(receiver, id)
                }
            }

            // Soon enough to meet the file on its way.
            val wait = if (bytes <= SMALL_LIMIT) SMALL_WAIT else LARGE_WAIT
            repeat(random.nextInt(MAX_FAULTS + 1)) {
                Thread.sleep(random.nextLong(wait.inWholeMilliseconds))
                fault(name)
            }
            (desktops + relay).filterNot { it.isOn }.forEach { it.start() }
            desktops.forEach { it.awaitRunning() }
            sandbox.note("$name: everyone is back")

            (desktops - sender).forEach { receiver -> check(name, bytes, id, checksum, receiver) }
            desktops.forEach { it.command("delete-file", id) }
            sender.removeFile(path)
        }

        private fun check(round: String, bytes: Long, id: String, checksum: String, receiver: Desktop) {
            val what = "$round ($bytes bytes) at ${receiver.name}"
            try {
                val took = await(what, ARRIVES) {
                    downloadIfNeeded(receiver, id)
                    receiver.file(id).isHere
                }
                val arrived = receiver.checksum(id)
                if (arrived == checksum) sandbox.note("$what: ARRIVED after $took") else fail("$what: OTHER BYTES")
            } catch (e: AssertionError) {
                val state = receiver.file(id)
                // Tells a file that a click brings from one that is stuck for good.
                receiver.command("download", id)
                val byHand = runCatching { await(what, AFTER_A_CLICK) { receiver.file(id).isHere } }
                fail("$what: LATE, it was '$state' after $ARRIVES; asked for again: ${byHand.getOrElse { "still missing" }}")
            }
        }

        private fun fail(what: String) {
            failures += what
            sandbox.note(what)
        }

        /** Large files are only fetched when the user asks. */
        private fun downloadIfNeeded(device: Desktop, id: String) {
            if (device.knowsFile(ROOM, id) && device.file(id).state == "NotDownloaded") device.command("download", id)
        }

        private fun fault(round: String) {
            val device = (desktops + relay).random(random)
            val pause = random.nextLong(MAX_FAULT.inWholeMilliseconds)
            val faults = mapOf<String, () -> Unit>(
                "crashes" to {
                    device.crash()
                    Thread.sleep(pause)
                    device.start()
                },
                "stays off after a crash" to { device.crash() },
                "is closed" to {
                    device.close()
                    Thread.sleep(pause)
                    device.start()
                },
                "sleeps" to {
                    device.freeze()
                    Thread.sleep(pause)
                    device.unfreeze()
                },
                "sleeps and starts again" to {
                    device.freeze()
                    Thread.sleep(pause)
                    device.restartFrozen()
                },
            )
            // Bob's router takes part whoever was picked, or it would hardly ever.
            if (random.nextInt(ROUTER_ONE_IN) == 0) {
                sandbox.note("$round: bob's router carries nothing for ${pause / 1000}s")
                bobHome.cutOff()
                Thread.sleep(pause)
                bobHome.reconnect()
            } else if (device.isOn) {
                val (what, act) = faults.entries.random(random)
                sandbox.note("$round: ${device.name} $what (${pause / 1000}s)")
                act()
            }
        }

        private fun randomSize(): Long = when (random.nextInt(10)) {
            0 -> EDGE_SIZES.random(random)
            in 1..5 -> random.nextLong(1, SMALL_LIMIT)
            in 6..8 -> random.nextLong(SMALL_LIMIT, AUTOMATIC_LIMIT)
            else -> random.nextLong(AUTOMATIC_LIMIT, LARGEST)
        }
    }

    private companion object {
        const val ROOM = "files"
        const val MIB = 1024L * 1024

        /** `smallFileMaxBytes` and `autoDownloadMaxBytes`. */
        const val SMALL_LIMIT = 10 * MIB
        const val AUTOMATIC_LIMIT = 250 * MIB
        const val LARGEST = 4096 * MIB
        val EDGE_SIZES = listOf(0L, 1L, MIB, MIB + 1, SMALL_LIMIT, SMALL_LIMIT + 1, AUTOMATIC_LIMIT, AUTOMATIC_LIMIT + 1)

        const val MAX_FAULTS = 3
        const val ROUTER_ONE_IN = 6
        val SMALL_WAIT = 3.seconds
        val LARGE_WAIT = 15.seconds
        val MAX_FAULT = 75.seconds

        /** Past the receiver's own request for a file that stopped arriving (`fileStallTimeout`, 10 minutes). */
        val ARRIVES = 20.minutes
        val AFTER_A_CLICK = 5.minutes
        val SESSION = 90.minutes
    }
}
