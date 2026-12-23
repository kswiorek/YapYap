package org.yapyap.testnet

import org.junit.After
import org.junit.Before
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Alice writes to Bob, who has just left, and closes the app soon after. Bob comes back while Alice is still away, so
 * only the relay can give him the message. The subclasses are the ways Bob leaves; each has a sandbox of its own, so
 * that they can run at the same time. Carol is online throughout and shares only the group room.
 */
abstract class SendThenCloseTests internal constructor(
    private val label: String,
    private val leave: (SimulatedDevice) -> Unit,
    private val comeBack: (SimulatedDevice) -> Unit,
) {
    private lateinit var sandbox: Sandbox
    private lateinit var alice: Desktop
    private lateinit var bob: Desktop
    private lateinit var carol: Desktop
    private lateinit var relay: Relay

    @Before
    fun setUp() {
        sandbox = Sandbox(label)
        alice = sandbox.desktop("alice")
        inParallel(
            { relay = sandbox.relay("relay", owner = alice) },
            { bob = sandbox.desktop("bob", sponsor = alice) },
            { carol = sandbox.desktop("carol", sponsor = alice) },
        )
        await("alice knowing both", 1.minutes) {
            alice.command("accounts").lines().map { it.substringBefore(' ') }.containsAll(listOf("bob", "carol"))
        }
        alice.command("create-room", PAIR, "bob")
        alice.command("create-room", GROUP, "bob", "carol")
        await("the rooms at bob", 2.minutes) { bob.command("rooms").lines().containsAll(listOf(PAIR, GROUP)) }
        await("the room at carol", 2.minutes) { GROUP in carol.command("rooms").lines() }
    }

    @After
    fun tearDown() {
        if (::sandbox.isInitialized) sandbox.close()
    }

    /** One test, so that one sandbox serves every delay and the result shows from which delay on it works. */
    @Test
    fun aliceClosesSoonAfterSending_bobIsAway_bobGetsTheMessagesFromTheRelay() {
        val withNewRelay = lostWhenClosingAfter(3.seconds, "relay just met, 3s")
        // From here on Alice knows how reliable the relay is: she gives it a score when her app starts, or within 15 minutes.
        alice.close()
        alice.start()
        alice.awaitOnline()
        val lost = withNewRelay + DELAYS.flatMap { lostWhenClosingAfter(it, "$it") }
        assertTrue(lost.isEmpty(), "Bob ($label) did not get: ${lost.joinToString()}")
    }

    /** Alice writes to both rooms and closes the app after [delay]; returns what Bob is missing with her away. */
    private fun lostWhenClosingAfter(delay: Duration, round: String): List<String> {
        ROOMS.forEach { alice.send(it, "before $round") }
        await("both messages at bob while he is there", 1.minutes) { ROOMS.all { bob.has(it, "before $round") } }
        Thread.sleep(TOGETHER.inWholeMilliseconds)

        leave(bob)
        Thread.sleep(AWAY_BEFORE_SEND.inWholeMilliseconds)
        sandbox.note("$round: bob is away ($label); alice sends")
        ROOMS.forEach { alice.send(it, "closing: $round") }
        Thread.sleep(delay.inWholeMilliseconds)
        sandbox.note("$round: alice closes the app")
        alice.close()
        sandbox.note("$round: alice is gone, bob comes back; the relay holds ${relay.heldMessages()}")
        comeBack(bob)
        bob.awaitOnline()
        val lost = missingAtBob(round)
        sandbox.note("$round: ${if (lost.isEmpty()) "DELIVERED by the relay" else "LOST while alice is away: $lost"}")

        alice.start()
        alice.awaitOnline()
        if (lost.isNotEmpty()) sandbox.note("$round: with alice back, still missing: ${missingAtBob(round)}")
        return lost.map { "$it ($round)" }
    }

    /** The rooms whose message has not reached Bob when [RELAY_PATIENCE] is over. */
    private fun missingAtBob(round: String): List<String> {
        val missing = ROOMS.toMutableList()
        val start = TimeSource.Monotonic.markNow()
        while (missing.isNotEmpty() && start.elapsedNow() < RELAY_PATIENCE) {
            missing.removeAll { bob.has(it, "closing: $round") }
            Thread.sleep(500)
        }
        return missing
    }

    private companion object {
        const val PAIR = "pair"
        const val GROUP = "group"
        val ROOMS = listOf(GROUP, PAIR)
        val DELAYS = listOf(0.seconds, 3.seconds, 15.seconds, 45.seconds)

        /** Long enough for the direct link between Alice and Bob: a dead one that still looks open loses messages. */
        val TOGETHER = 30.seconds
        val AWAY_BEFORE_SEND = 3.seconds
        val RELAY_PATIENCE = 60.seconds
    }
}

/** Bob closed the app: he said goodbye, so Alice knows that he is gone. */
class BobClosedTest : SendThenCloseTests("bob-closed", { it.close() }, { it.start() })

/** Bob's app died without a goodbye. */
class BobCrashedTest : SendThenCloseTests("bob-crashed", { it.crash() }, { it.start() })

/** Bob's device went silent with its connections open, so to Alice he still looks connected. */
class BobFrozenTest : SendThenCloseTests("bob-frozen", { it.freeze() }, { it.restartFrozen() })
