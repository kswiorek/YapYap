package org.yapyap.testnet

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Alice's computer sleeps with the app open and wakes up. Everybody else stayed on, so what she writes then has to arrive
 * soon after her network works again. A group per time that takes after the wake: until then the computer
 * already counts as connected, as with Wi-Fi that is up but carries nothing yet.
 */
abstract class WakeTests(private val label: String, private val networkBackAfter: Duration) {

    @Test
    fun messageWrittenOnWaking_arrivesSoonAfterTheNetworkIsBack() {
        Sandbox(label).use { sandbox ->
            val home = sandbox.home("alice")
            val alice = sandbox.desktop("alice", home = home)
            val bob = sandbox.desktop("bob", sponsor = alice)
            sandbox.befriend(alice, bob)
            alice.send("@bob", "before")
            await("the first message", 1.minutes) { bob.has("@alice", "before") }

            val took = (1..ROUNDS).map { round ->
                // Long enough for the links to count as stable.
                Thread.sleep(LINKS_SETTLE.inWholeMilliseconds)
                alice.freeze()
                home.cutOff()
                sandbox.note("alice sleeps")
                Thread.sleep(ASLEEP.inWholeMilliseconds)
                alice.unfreeze()
                sandbox.note("alice wakes up")
                Thread.sleep(networkBackAfter.inWholeMilliseconds)
                home.reconnect()
                sandbox.note("the network is back")
                alice.send("@bob", "round $round")
                await("round $round", 5.minutes) { bob.has("@alice", "round $round") }
                    .also { sandbox.note("round $round arrived after $it") }
            }

            assertTrue("arrived after $took", took.all { it < SOON })
        }
    }

    private companion object {
        const val ROUNDS = 3
        val LINKS_SETTLE = 65.seconds

        /** Longer than the gap by which the app notices that it slept (30 seconds). */
        val ASLEEP = 45.seconds

        /** At worst Tor was refreshed just before the network came back: the wait for the next time, and connecting. */
        val SOON = 30.seconds
    }
}

class WakeTest : WakeTests("wake", 0.seconds)

class WakeBeforeNetworkTest : WakeTests("wake-network-later", 25.seconds)

class WakeLongBeforeNetworkTest : WakeTests("wake-network-much-later", 75.seconds)
