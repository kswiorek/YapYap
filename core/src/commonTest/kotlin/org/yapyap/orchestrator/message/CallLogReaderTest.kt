package org.yapyap.orchestrator.message

import org.yapyap.orchestrator.runtime.message.CallLogChange
import org.yapyap.orchestrator.runtime.message.CallLogReader
import org.yapyap.orchestrator.runtime.message.CallLogSummary
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.DagPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

class CallLogReaderTest {
    private val start = Instant.fromEpochSeconds(1_700_000_000L)
    private val roomId = RoomId(Uuid.random())
    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val carol = AccountId("carol")

    private fun joined(account: AccountId, dev: Int = 1, at: Duration, first: Boolean = false) =
        node(account, dev, at, CallChange.JOINED, first)

    private fun left(account: AccountId, dev: Int = 1, at: Duration, last: Boolean = false) =
        node(account, dev, at, CallChange.LEFT, last)

    private fun node(account: AccountId, dev: Int, at: Duration, change: CallChange, boundary: Boolean) =
        DagPayload.Call(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = account,
            authorDeviceId = PeerId(dev.toString().padStart(64, '0')),
            prevIds = listOf(MessageId(Uuid.random())),
            createdAt = start + at,
            change = change,
            boundary = boundary,
        )

    private fun line(
        node: DagPayload.Call,
        startsCall: Boolean = false,
        endsCall: Boolean = false,
        call: CallLogSummary? = null,
    ) = MessageDisplayItem.Call(
        messageId = node.messageId,
        accountId = node.senderAccountId,
        timestamp = node.createdAt,
        change = if (node.change == CallChange.JOINED) CallLogChange.JOINED else CallLogChange.LEFT,
        startsCall = startsCall,
        endsCall = endsCall,
        call = call,
    )

    @Test
    fun read_normalCall_opensClosesAndMeasuresTheCall() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.minutes)
        val b2 = left(bob, at = 10.minutes)
        val a2 = left(alice, at = 14.minutes, last = true)

        val lines = CallLogReader.read(listOf(a1, b1, b2, a2), local = bob, live = false)

        assertEquals(
            line(a1, startsCall = true, call = CallLogSummary(14.minutes, ongoing = false, missed = false)),
            lines[a1.messageId],
        )
        assertEquals(line(b1), lines[b1.messageId])
        assertEquals(line(b2), lines[b2.messageId])
        assertEquals(line(a2, endsCall = true), lines[a2.messageId])
    }

    @Test
    fun read_callLocalNeverJoined_marksCallMissed() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.minutes)
        val b2 = left(bob, at = 5.minutes)
        val a2 = left(alice, at = 6.minutes, last = true)

        val lines = CallLogReader.read(listOf(a1, b1, b2, a2), local = carol, live = false)

        assertEquals(
            line(a1, startsCall = true, call = CallLogSummary(6.minutes, ongoing = false, missed = true)),
            lines[a1.messageId],
        )
        assertEquals(line(b1), lines[b1.messageId])
        assertEquals(line(b2), lines[b2.messageId])
        assertEquals(line(a2, endsCall = true), lines[a2.messageId])
    }

    @Test
    fun read_liveCallWithoutLeaves_isOngoingWithoutDuration() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.minutes)

        val lines = CallLogReader.read(listOf(a1, b1), local = carol, live = true)

        assertEquals(
            line(a1, startsCall = true, call = CallLogSummary(null, ongoing = true, missed = false)),
            lines[a1.messageId],
        )
        assertEquals(line(b1), lines[b1.messageId])
    }

    @Test
    fun read_crashedAloneNobodyCallsAgain_endsWithoutDurationAndMissed() {
        val a1 = joined(alice, at = 0.minutes, first = true)

        val lines = CallLogReader.read(listOf(a1), local = bob, live = false)

        assertEquals(
            line(a1, startsCall = true, call = CallLogSummary(null, ongoing = false, missed = true)),
            lines[a1.messageId],
        )
    }

    @Test
    fun read_crashedAloneThenLaterCall_closesFirstCallWithoutDuration() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.hours, first = true)

        val lines = CallLogReader.read(listOf(a1, b1), local = carol, live = false)

        assertEquals(
            line(a1, startsCall = true, call = CallLogSummary(null, ongoing = false, missed = true)),
            lines[a1.messageId],
        )
        assertEquals(
            line(b1, startsCall = true, call = CallLogSummary(null, ongoing = false, missed = true)),
            lines[b1.messageId],
        )
    }

    @Test
    fun read_crashedDeviceThenOtherLeavesLast_closesDanglingJoinAtThatLeave() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.minutes)
        val b2 = left(bob, at = 20.minutes, last = true)

        val lines = CallLogReader.read(listOf(a1, b1, b2), local = bob, live = false)

        assertEquals(
            line(a1, startsCall = true, call = CallLogSummary(20.minutes, ongoing = false, missed = false)),
            lines[a1.messageId],
        )
        assertEquals(line(b1), lines[b1.messageId])
        assertEquals(line(b2, endsCall = true), lines[b2.messageId])
    }

    @Test
    fun read_leaveAtTheSameMoment_durationEndsAtLatestLoggedLeave() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.minutes)
        val a2 = left(alice, at = 9.minutes)
        val b2 = left(bob, at = 10.minutes)
        val c1 = joined(carol, at = 2.hours, first = true)

        val lines = CallLogReader.read(listOf(a1, b1, a2, b2, c1), local = alice, live = false)

        assertEquals(
            line(a1, startsCall = true, call = CallLogSummary(10.minutes, ongoing = false, missed = false)),
            lines[a1.messageId],
        )
        assertEquals(line(b1), lines[b1.messageId])
        assertEquals(line(a2), lines[a2.messageId])
        assertEquals(line(b2), lines[b2.messageId])
        assertEquals(
            line(c1, startsCall = true, call = CallLogSummary(null, ongoing = false, missed = true)),
            lines[c1.messageId],
        )
    }

    @Test
    fun read_joinedFirstWithinStartTie_isPlainJoinOfTheSameCall() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 3.seconds, first = true)

        val lines = CallLogReader.read(listOf(a1, b1), local = carol, live = false)

        assertEquals(
            line(a1, startsCall = true, call = CallLogSummary(null, ongoing = false, missed = true)),
            lines[a1.messageId],
        )
        assertEquals(line(b1), lines[b1.messageId])
    }

    @Test
    fun read_joinedFirstAfterStartTie_opensNewCall() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 11.seconds, first = true)

        val lines = CallLogReader.read(listOf(a1, b1), local = carol, live = false)

        assertEquals(
            line(a1, startsCall = true, call = CallLogSummary(null, ongoing = false, missed = true)),
            lines[a1.messageId],
        )
        assertEquals(
            line(b1, startsCall = true, call = CallLogSummary(null, ongoing = false, missed = true)),
            lines[b1.messageId],
        )
    }

    @Test
    fun read_leaveAfterCallClosedByLast_isPlainLineOutsideCall() {
        val a1 = joined(alice, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.minutes)
        val a2 = left(alice, at = 5.minutes, last = true)
        val b2 = left(bob, at = 6.minutes)

        val lines = CallLogReader.read(listOf(a1, b1, a2, b2), local = bob, live = false)

        assertEquals(
            line(a1, startsCall = true, call = CallLogSummary(5.minutes, ongoing = false, missed = false)),
            lines[a1.messageId],
        )
        assertEquals(line(b1), lines[b1.messageId])
        assertEquals(line(a2, endsCall = true), lines[a2.messageId])
        assertEquals(line(b2), lines[b2.messageId])
    }

    @Test
    fun read_multiDeviceAccount_groupsJoinsAndLeavesIntoOneLine() {
        val a1 = joined(alice, dev = 1, at = 0.minutes, first = true)
        val a2 = joined(alice, dev = 2, at = 1.minutes)
        val a3 = left(alice, dev = 1, at = 5.minutes)
        val a4 = left(alice, dev = 2, at = 6.minutes, last = true)

        val lines = CallLogReader.read(listOf(a1, a2, a3, a4), local = alice, live = false)

        assertEquals(
            line(a1, startsCall = true, call = CallLogSummary(6.minutes, ongoing = false, missed = false)),
            lines[a1.messageId],
        )
        assertNull(lines[a2.messageId])
        assertNull(lines[a3.messageId])
        assertEquals(line(a4, endsCall = true), lines[a4.messageId])
    }

    @Test
    fun read_deviceSwitch_hasNoLinesForSwitchNodes() {
        val a1 = joined(alice, dev = 1, at = 0.minutes, first = true)
        val b1 = joined(bob, at = 1.minutes)
        val a2 = joined(alice, dev = 2, at = 5.minutes)
        val a3 = left(alice, dev = 1, at = 5.minutes + 1.seconds)

        val lines = CallLogReader.read(listOf(a1, b1, a2, a3), local = carol, live = true)

        assertEquals(
            line(a1, startsCall = true, call = CallLogSummary(null, ongoing = true, missed = false)),
            lines[a1.messageId],
        )
        assertEquals(line(b1), lines[b1.messageId])
        assertNull(lines[a2.messageId])
        assertNull(lines[a3.messageId])
    }

    @Test
    fun read_joinBeforeAnyCall_isPlainLine() {
        val a1 = joined(alice, at = 0.minutes)

        val lines = CallLogReader.read(listOf(a1), local = carol, live = false)

        assertEquals(line(a1), lines[a1.messageId])
    }

    @Test
    fun read_leaveEarlierThanOpener_clampsDurationToZero() {
        val a1 = joined(alice, at = 10.minutes, first = true)
        val a2 = left(alice, at = 5.minutes, last = true)

        val lines = CallLogReader.read(listOf(a1, a2), local = alice, live = false)

        assertEquals(
            line(a1, startsCall = true, call = CallLogSummary(Duration.ZERO, ongoing = false, missed = false)),
            lines[a1.messageId],
        )
        assertEquals(line(a2, endsCall = true), lines[a2.messageId])
    }

    @Test
    fun read_emptyInput_returnsNoLines() {
        val lines = CallLogReader.read(emptyList(), local = alice, live = true)

        assertTrue(lines.isEmpty())
    }
}
