package org.yapyap.testnet

import org.junit.After
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/**
 * A device that joins gets a history of many pages without a wait between them. Each page shows only which one comes
 * next, and one minute's wait at each made a history of 130 messages take five minutes.
 */
class LongHistoryTests {
    private val sandbox = Sandbox("long-history")

    @After
    fun tearDown() = sandbox.close()

    @Test
    fun secondDevice_addedAfterManyMessages_hasAllOfThemSoon() {
        val alice = sandbox.desktop("alice")
        val bob = sandbox.desktop("bob", sponsor = alice)
        sandbox.shareRoom(ROOM, alice, bob)
        repeat(MESSAGES) { alice.send(ROOM, "message $it") }

        sandbox.note("alice adds a second desktop")
        val alice2 = sandbox.secondDevice("alice-2", owner = alice)
        sandbox.note("alice-2 is onboarded")
        val took = await("the whole history on alice-2", 2.minutes) {
            ROOM in alice2.command("rooms").lines() && alice2.command("count", ROOM).toInt() >= MESSAGES
        }
        sandbox.note("alice-2 has all $MESSAGES messages $took after its onboarding")
    }

    private companion object {
        const val ROOM = "club"
        const val MESSAGES = 130
    }
}
