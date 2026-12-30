package org.yapyap.testnet

import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What Alice sees Bob as, and he himself on his other device (docs/modules/shown-status.md). Bob has a desktop he uses and a second device nobody does,
 * which stands in for a phone a push has woken.
 */
class ShownStatusTests {
    private val sandbox = Sandbox("shown-status")

    @After
    fun tearDown() = sandbox.close()

    @Test
    fun bobsStatus_followsHisUseAndHisChoice_notWhichDevicesAreReachable() {
        val alice = sandbox.desktop("alice")
        val bob = sandbox.desktop("bob", sponsor = alice)
        sandbox.befriend(alice, bob)
        val phone = sandbox.secondDevice("bob-phone", owner = bob)
        phone.awaitOnline()

        sandbox.note("bob uses his desktop, then leaves it, then is back")
        bob.command("active", "true")
        alice.awaitStatus("ONLINE")
        phone.awaitStatus("ONLINE")
        bob.command("active", "false")
        alice.awaitStatus("AWAY")
        phone.awaitStatus("AWAY")
        bob.command("active", "true")
        alice.awaitStatus("ONLINE")

        sandbox.note("bob chooses offline on the phone, and the desktop says it")
        phone.command("choose-status", "OFFLINE")
        alice.awaitStatus("OFFLINE")
        alice.send("@bob", "still arrives")
        await("the message at bob", 1.minutes) { bob.has("@alice", "still arrives") }
        phone.command("choose-status", "ONLINE")
        alice.awaitStatus("ONLINE")

        sandbox.note("bob closes the desktop; the phone gets messages in the background")
        bob.close()
        alice.awaitStatus("OFFLINE")
        alice.send("@bob", "in the background")
        await("the message on the phone", 2.minutes) { phone.has("@alice", "in the background") }
        // Longer than statusSilenceWait (10 s), after which a device without a status would count as online.
        repeat(QUIET_CHECKS) {
            Thread.sleep(1.seconds.inWholeMilliseconds)
            assertEquals("OFFLINE", alice.statusOfBob())
        }
    }

    private fun Desktop.awaitStatus(status: String): Duration =
        await("bob shown as $status", 2.minutes) { statusOfBob() == status }

    private fun Desktop.statusOfBob(): String =
        command("accounts").lines().first { it.startsWith("bob ") }.split(' ')[1]

    private companion object {
        const val QUIET_CHECKS = 20
    }
}
