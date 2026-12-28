package org.yapyap.testnet

import org.junit.After
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * The app stops saying that it is connecting with the first link it has to somebody, also while nobody can reach its own
 * address yet. What is written from then on arrives. Alice's address is never published here, so all of it goes over
 * links that she opened herself.
 */
class FirstLinkTests {
    private val sandbox = Sandbox("first-link")

    @After
    fun tearDown() = sandbox.close()

    @Test
    fun messagesWrittenAtTheFirstLink_whileNobodyCanReachTheSender_arrive() {
        val alice = sandbox.desktop("alice")
        val bob = sandbox.desktop("bob", sponsor = alice)
        val carol = sandbox.desktop("carol", sponsor = alice)
        sandbox.befriend(alice, bob)
        sandbox.befriend(alice, carol)
        sandbox.shareRoom(GROUP, alice, bob, carol)
        sandbox.hideAddress(alice)

        repeat(ROUNDS) { round ->
            alice.close()
            bob.send("@alice", "$round: while alice is away")
            startAndSendAtTheFirstLink(alice, "$round")
            bob.send("@alice", "$round: to alice")
            awaitMessage(alice, "@bob", "$round: while alice is away", 1.minutes)
            awaitMessage(alice, "@bob", "$round: to alice", 1.minutes)
            awaitMessage(bob, "@alice", "$round: direct", 1.minutes)
            awaitMessage(bob, GROUP, "$round: group", 1.minutes)
            awaitMessage(carol, "@alice", "$round: direct", 1.minutes)
            awaitMessage(carol, GROUP, "$round: group", 1.minutes)
        }

        sandbox.note("carol is away when alice starts, and comes back later")
        alice.close()
        carol.close()
        startAndSendAtTheFirstLink(alice, "carol away")
        awaitMessage(bob, "@alice", "carol away: direct", 1.minutes)
        carol.start()
        awaitMessage(carol, GROUP, "carol away: group", 5.minutes)
        // Only Alice has this one, and Carol cannot ask her for it: it waits for Alice's next try to reach Carol.
        awaitMessage(carol, "@alice", "carol away: direct", 5.minutes)
        check(alice.command("transport") == LINKED) { "Alice's address was published: ${alice.command("transport")}" }
    }

    /** Alice writes to everybody as soon as her app stops saying that it is connecting. */
    private fun startAndSendAtTheFirstLink(alice: Desktop, label: String) {
        alice.start()
        val linked = await("alice's first link", 2.minutes) { alice.command("transport") == LINKED }
        for (chat in listOf("@bob", "@carol")) alice.send(chat, "$label: direct")
        alice.send(GROUP, "$label: group")
        sandbox.note("$label: alice wrote at her first link, $linked after her start")
    }

    private fun awaitMessage(at: Desktop, room: String, text: String, timeout: Duration) {
        val took = await("\"$text\" in $room at ${at.name}", timeout) { at.has(room, text) }
        sandbox.note("${at.name} has \"$text\" in $room after ${took.inWholeMilliseconds} ms")
    }

    private companion object {
        const val GROUP = "group"
        const val ROUNDS = 4

        /** The status at which the banner goes away before the own address works. */
        const val LINKED = "WarmingUp(linked=true)"
    }
}
