package org.yapyap.testnet

import org.junit.After
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Both accounts add devices while they don't see each other. While Alice's desktop is off, Bob's first desktop adds a
 * second, and that one a third. Then the first goes off, the only one of Bob's desktops Alice knows, and Alice comes
 * back and adds a second desktop. The subclasses have a sandbox each, so that they can run at the same time.
 */
abstract class NewDevicesTests internal constructor(label: String) {
    private val sandbox = Sandbox(label)

    @After
    fun tearDown() = sandbox.close()

    internal class Network(val alice: List<Desktop>, val bob: List<Desktop>, private val relaysPerAccount: Map<String, Int>) {
        val desktops get() = alice + bob

        /** Whether [desktop] knows every device there is. */
        fun isKnownTo(desktop: Desktop): Boolean = devicesKnownTo(desktop) == mapOf(
            "alice" to alice.size + relaysPerAccount.getValue("alice"),
            "bob" to bob.size + relaysPerAccount.getValue("bob"),
        )
    }

    /** Runs the story with [aliceRelays] and [bobRelays] on throughout. Bob's first desktop is off at its end. */
    internal fun addDevicesApart(aliceRelays: Int, bobRelays: Int): Network {
        val alice = sandbox.desktop("alice")
        val bob = sandbox.desktop("bob", sponsor = alice)
        inParallel(
            { repeat(aliceRelays) { sandbox.relay("alice-relay-${it + 1}", owner = alice) } },
            { repeat(bobRelays) { sandbox.relay("bob-relay-${it + 1}", owner = bob) } },
        )
        sandbox.befriend(alice, bob)
        val relays = mapOf("alice" to aliceRelays, "bob" to bobRelays)
        val start = Network(listOf(alice), listOf(bob), relays)
        await("both knowing every device of the start", 2.minutes) { start.desktops.all { start.isKnownTo(it) } }

        sandbox.note("alice goes off; bob adds bob-2, which adds bob-3")
        alice.close()
        val bob2 = sandbox.secondDevice("bob-2", owner = bob)
        val bob3 = sandbox.secondDevice("bob-3", owner = bob2)
        sandbox.note("bob goes off; alice comes back and adds alice-2")
        bob.close()
        alice.start()
        alice.awaitOnline()
        val alice2 = sandbox.secondDevice("alice-2", owner = alice)
        return Network(listOf(alice, alice2), listOf(bob, bob2, bob3), relays)
    }

    internal fun awaitKnownTo(desktops: List<Desktop>, network: Network, timeout: Duration) {
        for (desktop in desktops) {
            val took = await("${desktop.name} knowing every device", timeout) { network.isKnownTo(desktop) }
            sandbox.note("${desktop.name} knows every device, $took after the one before")
        }
    }

    internal fun note(text: String) = sandbox.note(text)

    private companion object {
        /** How many devices of each account [desktop] knows, by the account's name. */
        fun devicesKnownTo(desktop: Desktop): Map<String, Int> =
            desktop.command("accounts").lines().filter { it.isNotEmpty() }
                .associate { it.substringBefore(' ') to it.substringAfterLast(' ').toInt() }
    }
}

/** With relays on, it doesn't matter that Bob's first desktop is gone. */
class NewDevicesWithRelaysTest : NewDevicesTests("new-devices-relays") {
    @Test
    fun devicesAddedApart_theirSponsorIsOff_everyoneKnowsEveryDevice() {
        val network = addDevicesApart(aliceRelays = 2, bobRelays = 1)
        val (_, bob2, bob3) = network.bob
        awaitKnownTo(network.alice + bob2 + bob3, network, timeout = 5.minutes)

        val (_, alice2) = network.alice
        alice2.send("@bob", "from a new device")
        await("a message between the newest devices", 2.minutes) { bob3.has("@alice", "from a new device") }
    }
}

/** Without relays nobody who is on can introduce them to each other, so it takes Bob's first desktop. */
class NewDevicesWithoutRelaysTest : NewDevicesTests("new-devices-alone") {
    @Test
    fun devicesAddedApart_theirSponsorComesBack_everyoneKnowsEveryDevice() {
        val network = addDevicesApart(aliceRelays = 0, bobRelays = 0)
        Thread.sleep(ALONE.inWholeMilliseconds)
        for (desktop in network.alice) note("${desktop.name} knows every device without bob: ${network.isKnownTo(desktop)}")

        note("bob comes back")
        val bob = network.bob.first()
        bob.start()
        bob.awaitOnline()
        awaitKnownTo(network.desktops, network, timeout = 5.minutes)
    }

    private companion object {
        /** Enough for a few rounds of pings between the devices that know each other. */
        val ALONE = 3.minutes
    }
}
