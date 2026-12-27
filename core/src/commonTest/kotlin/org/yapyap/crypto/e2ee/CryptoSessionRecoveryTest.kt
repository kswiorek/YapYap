package org.yapyap.crypto.e2ee

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.yapyap.crypto.e2ee.session.CryptoWireLimits
import org.yapyap.crypto.e2ee.session.DoubleRatchetSession
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/** Whatever happened to the sessions of a pair, both devices must be able to open each other's messages again. */
@OptIn(ExperimentalCoroutinesApi::class)
class CryptoSessionRecoveryTest {

    private val clock = FakeClock(epochSeconds(1_000_000L))
    private val peers = CryptoPeers(clock = clock)
    private val crypto = peers.crypto
    private val codec = testCryptoWireCodec()

    @AfterTest
    fun closePeers() = peers.close()

    /** Two fresh devices, the one with the lower id first: the tie-break between sessions depends on it. */
    private suspend fun lowAndHigh(on: CryptoPeers = peers): Pair<CryptoDevice, CryptoDevice> {
        val (low, high) = listOf(on.identity("alice"), on.identity("bob")).sortedBy { it.device.deviceId.id }
        return on.device(low, high) to on.device(high, low)
    }

    /** Runs [test] on a fresh pair, once with the first device's id the lower and once the higher. */
    private suspend fun bothWays(test: suspend (a: CryptoDevice, b: CryptoDevice) -> Unit) {
        for (lowFirst in listOf(true, false)) {
            val (low, high) = lowAndHigh()
            if (lowFirst) test(low, high) else test(high, low)
        }
    }

    /**
     * [count] messages from [from] that never arrive. All but the first only advance the ratchet, which is what sending
     * them does, without writing the session once for each.
     */
    private suspend fun burn(from: CryptoDevice, to: CryptoDevice, count: Int) {
        from.send(to)
        val session = from.canonical(to)!!
        val ratchet = DoubleRatchetSession.fromState(crypto, session.ratchetState)
        repeat(count - 1) { ratchet.encrypt(byteArrayOf(0)) }
        from.store.save(session.copy(ratchetState = ratchet.snapshot()))
    }

    private suspend fun deliver(from: CryptoDevice, to: CryptoDevice, text: String = "m") {
        assertEquals(text, to.receive(from, from.send(to, text)).decodeToString())
    }

    private suspend fun establish(a: CryptoDevice, b: CryptoDevice) {
        deliver(a, b)
        deliver(b, a)
        deliver(a, b)
        clock.advanceBy(1.hours)
    }

    private suspend fun assertFlowsBothWays(a: CryptoDevice, b: CryptoDevice) = repeat(3) {
        deliver(a, b, "a-to-b $it")
        deliver(b, a, "b-to-a $it")
    }

    /** What the router does with [org.yapyap.crypto.e2ee.manager.CryptoSessionManager.sessionRestarts]: the peers named. */
    private fun TestScope.restartsOf(side: CryptoDevice): Channel<Unit> {
        val restarts = Channel<Unit>(Channel.UNLIMITED)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler), CoroutineStart.UNDISPATCHED) {
            side.manager.sessionRestarts.collect { restarts.send(Unit) }
        }
        return restarts
    }

    @Test
    fun decrypt_moreMessagesLostThanTheRatchetStepsOver_theReceiversNextMessageRepairsBothWays() = runTest {
        bothWays { a, b ->
            establish(a, b)
            val restarts = restartsOf(b)
            burn(a, b, CryptoWireLimits.MAX_SKIP_PER_CHAIN_STEP + 1)

            assertFailsWith<CryptoSessionException> { b.receive(a, a.send(b)) }

            assertNotNull(restarts.tryReceive().getOrNull())
            deliver(b, a)
            assertFlowsBothWays(a, b)
        }
    }

    @Test
    fun decrypt_firstMessagesLostBeyondWhatTheRatchetStepsOver_repairs() = runTest {
        bothWays { a, b ->
            burn(a, b, CryptoWireLimits.MAX_SKIP_PER_CHAIN_STEP + 1)

            assertFailsWith<CryptoSessionException.MessageSkipExceeded> { b.receive(a, a.send(b)) }

            deliver(b, a)
            assertFlowsBothWays(a, b)
        }
    }

    @Test
    fun decrypt_ourSessionsWithThePeerAreGone_repairs() = runTest {
        bothWays { a, b ->
            establish(a, b)
            b.store.deletePeer(a.id)

            assertFailsWith<CryptoSessionException.NoSession> { b.receive(a, a.send(b)) }

            deliver(b, a)
            assertFlowsBothWays(a, b)
        }
    }

    @Test
    fun decrypt_handshakeOnAPrekeyWeNoLongerHold_repairs() = runTest {
        bothWays { a, b ->
            val otherPreKey = peers.identity("rotated").signedPreKey
            val rotated = peers.device(b.keys.copy(signedPreKey = otherPreKey), a.keys)

            assertFailsWith<CryptoSessionException.UnknownSignedPreKey> { rotated.receive(a, a.send(rotated)) }

            deliver(rotated, a)
            assertFlowsBothWays(a, rotated)
        }
    }

    @Test
    fun decrypt_bothGaveUpAtOnce_converge() = runTest {
        bothWays { a, b ->
            establish(a, b)
            burn(a, b, CryptoWireLimits.MAX_SKIP_PER_CHAIN_STEP + 1)
            burn(b, a, CryptoWireLimits.MAX_SKIP_PER_CHAIN_STEP + 1)
            val fromA = a.send(b)
            val fromB = b.send(a)
            assertFailsWith<CryptoSessionException> { b.receive(a, fromA) }
            assertFailsWith<CryptoSessionException> { a.receive(b, fromB) }

            val restartOfA = a.send(b)
            val restartOfB = b.send(a)
            b.receive(a, restartOfA)
            a.receive(b, restartOfB)

            assertFlowsBothWays(a, b)
            assertEquals(1, listOf(a to b, b to a).count { (x, y) ->
                x.canonical(y)!!.meta.role == SessionRole.INITIATOR
            })
        }
    }

    @Test
    fun decrypt_framesOfTheBrokenSessionKeepComing_theNewSessionStays() = runTest {
        bothWays { a, b ->
            establish(a, b)
            burn(a, b, CryptoWireLimits.MAX_SKIP_PER_CHAIN_STEP + 1)
            val held = List(5) { a.send(b) }
            assertFailsWith<CryptoSessionException> { b.receive(a, held[0]) }
            assertFlowsBothWays(b, a)
            val generation = b.canonical(a)!!.meta.sessionGeneration
            val restarts = restartsOf(b)

            for (frame in held) {
                clock.advanceBy(9.hours)
                assertFailsWith<CryptoSessionException> { b.receive(a, frame) }
            }

            assertNull(restarts.tryReceive().getOrNull())
            assertEquals(generation, b.canonical(a)!!.meta.sessionGeneration)
            assertFlowsBothWays(a, b)
        }
    }

    @Test
    fun decrypt_peersNewSessionDoesNotOpenEither_isNotAnsweredWithAnotherWithinTheCooldown() = runTest {
        val (a, b) = lowAndHigh()
        establish(a, b)
        b.store.deletePeer(a.id)
        val restarts = restartsOf(b)
        assertFailsWith<CryptoSessionException> { b.receive(a, a.send(b)) }
        val ours = codec.decodeSessionWireFrame(b.send(a)).sessionGeneration
        assertNotNull(restarts.tryReceive().getOrNull())

        val unopenable = codec.decodeSessionWireFrame(a.send(b)).copy(sessionGeneration = ours + 1)
        assertFailsWith<CryptoSessionException> { b.receive(a, codec.encode(unopenable)) }
        assertNull(restarts.tryReceive().getOrNull())

        clock.advanceBy(2.minutes)
        assertFailsWith<CryptoSessionException> { b.receive(a, codec.encode(unopenable)) }
        assertNotNull(restarts.tryReceive().getOrNull())
        assertEquals(ours + 2, codec.decodeSessionWireFrame(b.send(a)).sessionGeneration)
    }

    @Test
    fun decrypt_garbledGeneration_doesNotUseUpTheCounter() = runTest {
        val (a, b) = lowAndHigh()
        establish(a, b)
        val garbled = codec.decodeSessionWireFrame(a.send(b)).copy(sessionGeneration = Int.MAX_VALUE)

        assertFailsWith<CryptoSessionException> { b.receive(a, codec.encode(garbled)) }

        assertTrue(codec.decodeSessionWireFrame(b.send(a)).sessionGeneration < 10_000)
        assertFlowsBothWays(b, a)
    }

    @Test
    fun decrypt_secondCopyOnAnOldChain_keepsTheSession() = runTest {
        bothWays { a, b ->
            establish(a, b)
            // Two overtaken by a third: the chain keeps the second one's key when the first is opened.
            val late = a.send(b)
            a.send(b)
            deliver(a, b)
            deliver(b, a)
            deliver(a, b)
            b.receive(a, late)
            val generation = b.canonical(a)!!.meta.sessionGeneration
            val restarts = restartsOf(b)

            assertFailsWith<CryptoSessionException.SupersededDhChain> { b.receive(a, late) }

            assertNull(restarts.tryReceive().getOrNull())
            assertEquals(generation, b.canonical(a)!!.meta.sessionGeneration)
        }
    }

    @Test
    fun decrypt_lateFirstMessage_opensAndLeavesTheWorkingSession() = runTest {
        bothWays { a, b ->
            val late = a.send(b, "late")
            // B's own first message reaches A meanwhile, and A answers on whichever session won there.
            val fromB = b.send(a)
            a.receive(b, fromB)
            b.receive(a, a.send(b))
            val working = b.canonical(a)!!.meta

            assertEquals("late", b.receive(a, late).decodeToString())

            val after = b.canonical(a)!!.meta
            assertEquals(working.role to working.sessionGeneration, after.role to after.sessionGeneration)

            // One direction stays quiet for longer than superseded sessions are kept.
            repeat(5) {
                clock.advanceBy(1.days)
                deliver(a, b)
                a.maintain(b)
                b.maintain(a)
            }
            assertFlowsBothWays(b, a)
        }
    }

    @Test
    fun decrypt_onlySessionsOfThePairAreOneCanonicalAndActive_afterRecovery() = runTest {
        bothWays { a, b ->
            establish(a, b)
            b.store.deletePeer(a.id)
            assertFailsWith<CryptoSessionException> { b.receive(a, a.send(b)) }
            assertFlowsBothWays(b, a)

            for ((x, y) in listOf(a to b, b to a)) {
                val active = x.sessions(y).filter { it.meta.status == SessionStatus.ACTIVE }
                assertTrue(active.single().canonical)
            }
        }
    }

    /**
     * Random loss, reordering, long gaps, pruning and lost state on both devices, then a quiet network: whatever the
     * sessions went through, both directions must open again within a few messages.
     */
    @Test
    fun anyHistory_thenAWorkingNetwork_bothDirectionsOpenAgain() = runTest(timeout = 5.minutes) {
        // In memory: the histories are thousands of messages, and the stores' own rules have their tests.
        val inMemory = CryptoPeers(clock = clock, inMemoryStores = true)
        repeat(FUZZ_RUNS) { seed ->
            val random = Random(seed)
            val sides = lowAndHigh(inMemory).toList()
            val restarts = sides.map { restartsOf(it) }
            // Frames on their way to each side.
            val wires = List(2) { mutableListOf<ByteArray>() }
            val history = StringBuilder("seed=$seed ")

            suspend fun send(from: Int) {
                wires[1 - from] += sides[from].send(sides[1 - from])
            }

            suspend fun receive(to: Int, frame: ByteArray): Boolean {
                val opened = try {
                    sides[to].receive(sides[1 - to], frame)
                    true
                } catch (_: CryptoSessionException) {
                    false
                }
                while (restarts[to].tryReceive().isSuccess) send(to)
                return opened
            }

            repeat(random.nextInt(5, 60)) {
                val side = random.nextInt(2)
                val peer = sides[1 - side]
                when (random.nextInt(20)) {
                    in 0..6 -> send(side)
                    in 7..12 -> wires[side].takeIf { it.isNotEmpty() }
                        ?.let { receive(side, it.removeAt(if (random.nextBoolean()) 0 else random.nextInt(it.size))) }

                    13 -> wires[side].clear()
                    14 -> {
                        burn(sides[side], peer, random.nextInt(200, 300))
                        history.append("burn$side ")
                    }
                    15, 16 -> clock.advanceBy(random.nextInt(1, 48).hours)
                    17 -> {
                        clock.advanceBy(random.nextInt(3, 20).days)
                        wires.forEach { it.clear() }
                        for (i in 0..1) sides[i].maintain(sides[1 - i])
                        history.append("idle ")
                    }

                    18 -> sides[side].sessions(peer).randomOrNull(random)?.let {
                        sides[side].store.deleteSession(peer.id, it.meta.role, it.meta.sessionGeneration)
                        history.append("loseRow$side ")
                    }

                    19 -> if (random.nextInt(3) == 0) {
                        sides[side].forget(peer)
                        history.append("loseAll$side ")
                    }
                }
            }

            // From here on everything arrives, in order.
            var goodRounds = 0
            var rounds = 0
            while (goodRounds < 3) {
                assertTrue(rounds++ < MAX_REPAIR_ROUNDS, "still broken after $rounds rounds: $history")
                clock.advanceBy(2.minutes)
                var allOpened = true
                for (from in 0..1) {
                    send(from)
                    while (wires.any { it.isNotEmpty() }) {
                        for (to in 0..1) while (wires[to].isNotEmpty()) {
                            allOpened = receive(to, wires[to].removeAt(0)) && allOpened
                        }
                    }
                }
                if (allOpened) goodRounds++ else goodRounds = 0
            }
        }
    }

    private companion object {
        const val FUZZ_RUNS = 150
        const val MAX_REPAIR_ROUNDS = 8
    }
}
