package org.yapyap.testnet

import org.junit.AfterClass
import org.junit.Before
import org.junit.BeforeClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Bob has a desktop and a phone, Alice a desktop, and each has a relay that pushes for the same Firebase project. The phone is a node
 * that is switched off until the push server gets a push for it (docs/modules/testnet.md): what Android itself does with a push
 * is not part of this.
 */
class PushTests {

    /** Everybody is on but the phone, which sleeps, and nothing waits from the test before. */
    @Before
    fun setUp() {
        inParallel({ on(alice) }, { on(bob) }, { on(aliceRelay) }, { on(bobRelay) }, { on(phone) })
        alice.awaitOnline()
        bob.awaitOnline()
        aliceRelay.awaitOnline()
        bobRelay.awaitOnline()
        phone.awaitOnline()
        val settled = "settled ${System.nanoTime()}"
        alice.send(BOB, settled)
        await("everything in sync", 2.minutes) { bob.has(ALICE, settled) && phone.has(ALICE, settled) }
        bob.command("read", ALICE)
        bob.command("active", "true")
        phone.close()
        // A provider doesn't push to the same phone again within pushGatewayCoalesce (5 s).
        Thread.sleep(COALESCE.inWholeMilliseconds)
        pushesBefore = pushes.count(TOKEN)
    }

    @Test
    fun message_desktopOff_phoneIsWokenAndGetsIt() {
        bob.close()
        alice.send(BOB, "desktop off")

        awaitPush(30.seconds)
        phone.start()
        await("the message on the phone", ARRIVAL) { phone.has(ALICE, "desktop off") }
    }

    @Test
    fun message_senderClosesAtOnce_phoneIsWokenAndGetsItFromTheRelay() {
        bob.close()
        // Alice's app notices that the desktop is gone.
        Thread.sleep(5_000)
        sendAndClose("sender gone")
    }

    @Test
    fun message_desktopJustClosedAndSenderClosesAtOnce_phoneIsWokenAndGetsItFromTheRelay() {
        bob.close()
        sendAndClose("both gone")
    }

    private fun sendAndClose(text: String) {
        alice.send(BOB, text)
        alice.close()

        awaitPush(30.seconds)
        phone.start()
        await("the message on the phone", ARRIVAL) { phone.has(ALICE, text) }
    }

    @Test
    fun message_userAtTheDesktop_phoneIsLeftAlone() {
        alice.send(BOB, "at the desktop")

        await("the message on the desktop", 30.seconds) { bob.has(ALICE, "at the desktop") }
        // Longer than a desktop has to confirm it (pushDesktopAckWait).
        Thread.sleep(QUIET.inWholeMilliseconds)
        assertEquals(pushesBefore, pushes.count(TOKEN))
    }

    @Test
    fun message_userAwayFromTheDesktop_desktopHasThePhoneWoken() {
        bob.command("active", "false")
        alice.send(BOB, "away")

        awaitPush(30.seconds)
        phone.start()
        await("the message on the phone", ARRIVAL) { phone.has(ALICE, "away") }
    }

    @Test
    fun message_userLeavesWithItUnread_phoneIsWokenThen() {
        alice.send(BOB, "left unread")
        await("the message on the desktop", 30.seconds) { bob.has(ALICE, "left unread") }
        Thread.sleep(QUIET.inWholeMilliseconds)
        assertEquals(pushesBefore, pushes.count(TOKEN))

        bob.command("active", "false")
        awaitPush(30.seconds)
    }

    @Test
    fun message_desktopFrozenWithItsLinkOpen_phoneIsWoken() {
        bob.freeze()
        alice.send(BOB, "frozen")

        // relayBackupAfter (10 s) makes the delivery doubtful, and the desktop then has pushDesktopAckWait (10 s).
        awaitPush(75.seconds)
        bob.restartFrozen()
    }

    @Test
    fun messageReadOnTheDesktop_phoneSyncsLaterWithTheDesktopOff_nothingIsUnread() {
        alice.send(BOB, "read at the desktop")
        await("the message on the desktop", 30.seconds) { bob.has(ALICE, "read at the desktop") }
        bob.command("read", ALICE)
        bob.close()

        phone.start()
        await("the message on the phone", ARRIVAL) { phone.has(ALICE, "read at the desktop") }
        await("nothing unread on the phone", 30.seconds) { phone.unread(ALICE) == 0 }
    }

    @Test
    fun messagesWhileEverythingIsOff_arriveCompleteAndInTheSendersOrder() {
        bob.close()
        val sent = (1..BACKLOG).map { "backlog $it" }
        sent.forEach { alice.send(BOB, it) }
        awaitPush(30.seconds)
        await("all of them at Alice", 10.seconds) { alice.messages(BOB).containsAll(sent) }
        val atAlice = alice.messages(BOB).filter { it in sent }
        alice.close()

        phone.start()
        await("all of them on the phone", ARRIVAL) { phone.messages(ALICE).containsAll(sent) }
        // Not the order they were sent in: that of one second's messages is by their random ids.
        assertEquals(atAlice, phone.messages(ALICE).filter { it in sent })
        sandbox.note("unread on the phone right away: ${phone.unread(ALICE)}")
        // What Bob read on his desktop before, the phone is told as it wakes up, maybe after the messages.
        val took = await("only the backlog unread on the phone", 30.seconds) { phone.unread(ALICE) == BACKLOG }
        sandbox.note("only the backlog is unread after $took")
    }

    @Test
    fun call_phoneIsWokenAtOnceAndRings() {
        alice.command("call", BOB)

        awaitPush(15.seconds)
        phone.start()
        // Well within the 90 seconds a call rings.
        await("the phone ringing", 35.seconds) { phone.command("ringing") == ALICE }
        assertEquals(ALICE, bob.command("ringing"))
        alice.command("hang-up")
        await("quiet on both", 15.seconds) { phone.command("ringing").isEmpty() && bob.command("ringing").isEmpty() }
    }

    @Test
    fun message_alicesRelayHangs_bobsRelayPushes() = pushWithout(aliceRelay)

    @Test
    fun message_bobsRelayHangs_alicesRelayPushes() = pushWithout(bobRelay)

    /** One of the two is asked first, and only the other can push. */
    private fun pushWithout(relay: Relay) {
        bob.close()
        relay.freeze()
        try {
            alice.send(BOB, "${relay.name} hangs")
            // A provider has pushWakeMessageAttemptTimeout (30 s) to answer.
            awaitPush(60.seconds)
        } finally {
            relay.unfreeze()
        }
        phone.start()
        await("the message on the phone", ARRIVAL) { phone.has(ALICE, "${relay.name} hangs") }
    }

    @Test
    fun message_noProviderReachable_senderIsToldAndTheWakeIsMadeUpFor() {
        bob.close()
        inParallel({ aliceRelay.close() }, { bobRelay.close() })
        alice.send(BOB, "no provider")
        // unwakeableAfter (1 min) passes first.
        await("Alice told that nobody can wake Bob", 2.minutes) { alice.command("unwakeable") == "bob" }
        assertEquals(pushesBefore, pushes.count(TOKEN))

        aliceRelay.start()
        aliceRelay.awaitOnline()
        awaitPush(2.minutes)
        await("the notice gone", 30.seconds) { alice.command("unwakeable").isEmpty() }
    }

    @Test
    fun phoneWithUnifiedPush_isWokenThroughItsEndpoint() {
        phone.start()
        phone.awaitOnline()
        phone.command("wake-by-unified-push", "https://push.example/up/bob")
        try {
            await("the endpoint known to Alice", 1.minutes) { alice.isSettledWith(phone) }
            phone.close()
            bob.close()
            alice.send(BOB, "unified push")
            await("a push at the endpoint", 45.seconds) { pushes.count("bob") > 0 }
            assertEquals(pushesBefore, pushes.count(TOKEN))
            phone.start()
            await("the message on the phone", ARRIVAL) { phone.has(ALICE, "unified push") }
        } finally {
            on(phone)
            phone.awaitOnline()
            registerPhone()
        }
    }

    /** A message from [other] arrived after what it published before, which travels the same way. */
    private fun Desktop.isSettledWith(other: Desktop): Boolean {
        val text = "marker"
        if (!other.has(ALICE, text)) other.send(ALICE, text)
        return has(BOB, text)
    }

    private fun on(device: SimulatedDevice) {
        if (!device.isOn) device.start()
    }

    private fun awaitPush(timeout: Duration) {
        val took = await("a push for Bob's phone", timeout) { pushes.count(TOKEN) > pushesBefore }
        sandbox.note("the push came after $took")
    }

    private var pushesBefore = 0

    companion object {
        private const val TOKEN = "bobs-phone"
        private const val PROJECT = "testnet-project"
        private const val BOB = "@bob"
        private const val ALICE = "@alice"
        private const val BACKLOG = 30
        private val COALESCE = 6.seconds
        private val QUIET = 20.seconds

        /** From the phone's start: Tor has to connect first. */
        private val ARRIVAL = 60.seconds

        private lateinit var sandbox: Sandbox
        private lateinit var pushes: Pushes
        private lateinit var alice: Desktop
        private lateinit var bob: Desktop
        private lateinit var phone: Desktop
        private lateinit var aliceRelay: Relay
        private lateinit var bobRelay: Relay

        @BeforeClass
        @JvmStatic
        fun startSandbox() {
            sandbox = Sandbox("push")
            pushes = sandbox.pushes()
            alice = sandbox.desktop("alice")
            inParallel(
                { aliceRelay = sandbox.relay("alice-relay", owner = alice) },
                { bob = sandbox.desktop("bob", sponsor = alice) },
            )
            phone = sandbox.secondDevice("phone", owner = bob)
            bobRelay = sandbox.relay("bob-relay", owner = bob)
            sandbox.befriend(alice, bob)
            val project = FirebaseProject(PROJECT)
            aliceRelay.host(project.services)
            bobRelay.host(project.services)
            await("both providers known to the phone", 2.minutes) {
                phone.command("gateways").lines().count { PROJECT in it } == 2
            }
            registerPhone()
        }

        private fun registerPhone() {
            phone.command("wake-by-fcm", PROJECT, TOKEN)
            await("the phone's token on the chain", 1.minutes) { "Fcm" in phone.command("push-target") }
        }

        @AfterClass
        @JvmStatic
        fun stopSandbox() {
            if (::sandbox.isInitialized) sandbox.close()
        }
    }
}
