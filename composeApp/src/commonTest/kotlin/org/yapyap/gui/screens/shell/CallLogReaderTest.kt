package org.yapyap.gui.screens.shell

import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.CallChange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

class CallLogReaderTest {
    private val start = Instant.fromEpochSeconds(1_700_000_000L)
    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val carol = AccountId("carol")

    private fun joined(account: AccountId, dev: Int = 1, at: Duration, first: Boolean = false) =
        node(account, dev, at, CallChange.JOINED, first)

    private fun left(account: AccountId, dev: Int = 1, at: Duration, last: Boolean = false) =
        node(account, dev, at, CallChange.LEFT, last)

    private fun node(account: AccountId, dev: Int, at: Duration, change: CallChange, boundary: Boolean) =
        MessageDisplayItem.Call(
            messageId = MessageId(Uuid.random()),
            accountId = account,
            timestamp = start + at,
            device = PeerId("device-$dev"),
            change = change,
            boundary = boundary,
        )

    private fun ended(duration: Duration?, missed: Boolean) =
        CallLogSummary(duration, ongoing = false, missed = missed)

    private val ongoing = CallLogSummary(null, ongoing = true, missed = false)

    @Test
    fun read_normalCall_measuresTheCallOnItsOpener() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.minutes)
        val b2 = left(bob, at = 10.minutes)
        val a2 = left(alice, at = 14.minutes, last = true)

        val calls = CallLogReader.read(listOf(a1, b1, b2, a2), local = bob, live = false)

        assertEquals(mapOf(a1.messageId to ended(14.minutes, missed = false)), calls)
    }

    @Test
    fun read_callLocalNeverJoined_marksCallMissed() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.minutes)
        val b2 = left(bob, at = 5.minutes)
        val a2 = left(alice, at = 6.minutes, last = true)

        val calls = CallLogReader.read(listOf(a1, b1, b2, a2), local = carol, live = false)

        assertEquals(mapOf(a1.messageId to ended(6.minutes, missed = true)), calls)
    }

    @Test
    fun read_liveCallWithoutLeaves_isOngoingWithoutDuration() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.minutes)

        val calls = CallLogReader.read(listOf(a1, b1), local = carol, live = true)

        assertEquals(mapOf(a1.messageId to ongoing), calls)
    }

    @Test
    fun read_crashedAloneNobodyCallsAgain_endsWithoutDurationAndMissed() {
        val a1 = joined(alice, at = 0.minutes, first = true)

        val calls = CallLogReader.read(listOf(a1), local = bob, live = false)

        assertEquals(mapOf(a1.messageId to ended(null, missed = true)), calls)
    }

    @Test
    fun read_crashedAloneThenLaterCall_closesFirstCallWithoutDuration() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.hours, first = true)

        val calls = CallLogReader.read(listOf(a1, b1), local = carol, live = false)

        assertEquals(
            mapOf(a1.messageId to ended(null, missed = true), b1.messageId to ended(null, missed = true)),
            calls,
        )
    }

    @Test
    fun read_crashedDeviceThenOtherLeavesLast_closesDanglingJoinAtThatLeave() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.minutes)
        val b2 = left(bob, at = 20.minutes, last = true)

        val calls = CallLogReader.read(listOf(a1, b1, b2), local = bob, live = false)

        assertEquals(mapOf(a1.messageId to ended(20.minutes, missed = false)), calls)
    }

    @Test
    fun read_leaveAtTheSameMoment_durationEndsAtLatestLoggedLeave() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.minutes)
        val a2 = left(alice, at = 9.minutes)
        val b2 = left(bob, at = 10.minutes)
        val c1 = joined(carol, at = 2.hours, first = true)

        val calls = CallLogReader.read(listOf(a1, b1, a2, b2, c1), local = alice, live = false)

        assertEquals(
            mapOf(a1.messageId to ended(10.minutes, missed = false), c1.messageId to ended(null, missed = true)),
            calls,
        )
    }

    @Test
    fun read_joinedFirstWithinStartTie_joinsTheSameCall() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 3.seconds, first = true)

        val calls = CallLogReader.read(listOf(a1, b1), local = bob, live = false)

        assertEquals(mapOf(a1.messageId to ended(null, missed = false)), calls)
    }

    @Test
    fun read_joinedFirstAfterStartTie_opensNewCall() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 11.seconds, first = true)

        val calls = CallLogReader.read(listOf(a1, b1), local = carol, live = false)

        assertEquals(
            mapOf(a1.messageId to ended(null, missed = true), b1.messageId to ended(null, missed = true)),
            calls,
        )
    }

    @Test
    fun read_leaveAfterCallClosedByLast_doesNotLengthenTheCall() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.minutes)
        val a2 = left(alice, at = 5.minutes, last = true)
        val b2 = left(bob, at = 6.minutes)

        val calls = CallLogReader.read(listOf(a1, b1, a2, b2), local = bob, live = false)

        assertEquals(mapOf(a1.messageId to ended(5.minutes, missed = false)), calls)
    }

    @Test
    fun read_multiDeviceAccount_isOneCallUntilItsLastDeviceLeaves() {
        val a1 = joined(alice, dev = 1, at = 0.minutes, first = true)
        val a2 = joined(alice, dev = 2, at = 1.minutes)
        val a3 = left(alice, dev = 1, at = 5.minutes)
        val a4 = left(alice, dev = 2, at = 6.minutes, last = true)

        val calls = CallLogReader.read(listOf(a1, a2, a3, a4), local = alice, live = false)

        assertEquals(mapOf(a1.messageId to ended(6.minutes, missed = false)), calls)
    }

    @Test
    fun read_deviceSwitch_keepsTheCallGoing() {
        val a1 = joined(alice, dev = 1, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.minutes)
        val a2 = joined(alice, dev = 2, at = 5.minutes)
        val a3 = left(alice, dev = 1, at = 5.minutes + 1.seconds)

        val calls = CallLogReader.read(listOf(a1, b1, a2, a3), local = carol, live = true)

        assertEquals(mapOf(a1.messageId to ongoing), calls)
    }

    @Test
    fun read_joinBeforeAnyCall_belongsToNoCall() {
        val a1 = joined(alice, at = 0.minutes)

        val calls = CallLogReader.read(listOf(a1), local = carol, live = false)

        assertTrue(calls.isEmpty())
    }

    @Test
    fun read_leaveEarlierThanOpener_clampsDurationToZero() {
        val a1 = joined(alice, at = 10.minutes, first = true)
        val a2 = left(alice, at = 5.minutes, last = true)

        val calls = CallLogReader.read(listOf(a1, a2), local = alice, live = false)

        assertEquals(mapOf(a1.messageId to ended(Duration.ZERO, missed = false)), calls)
    }

    @Test
    fun read_emptyInput_returnsNoCalls() {
        val calls = CallLogReader.read(emptyList(), local = alice, live = true)

        assertTrue(calls.isEmpty())
    }
}
