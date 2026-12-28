package org.yapyap.protection.envelope

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.CryptoPeers
import org.yapyap.protection.ProtectionDisposition
import org.yapyap.protection.ProtectionException
import org.yapyap.protection.ProtectionReason
import org.yapyap.protection.sampleSignalProtectionPair
import org.yapyap.protection.sampleWebRtcSignal
import org.yapyap.protocol.envelopes.SignalHeader
import org.yapyap.protocol.envelopes.WebRtcSessionId
import org.yapyap.protocol.envelopes.WebRtcSignalKind
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class WebRtcSignalProtectionTest {

    private val peers = CryptoPeers()

    @AfterTest
    fun closePeers() = peers.close()

    @Test
    fun seal_open_roundTrip() = runTest {
        val pair = sampleSignalProtectionPair(peers)
        val input = sampleWebRtcSignal(pair.sourcePeer, pair.targetPeer)
        val content = pair.sender.seal(input)
        val opened = pair.receiver.open(content, SignalHeader.of(input), pair.sourcePeer, pair.targetPeer)
        assertEquals(input.kind, opened.kind)
        assertEquals(input.source, opened.source)
        assertEquals(input.target, opened.target)
        assertEquals(input.sourceSession, opened.sourceSession)
        assertEquals(input.targetSession, opened.targetSession)
        assertContentEquals(input.payload, opened.payload)
    }

    @Test
    fun seal_open_emptyRefusal_roundTrip() = runTest {
        val pair = sampleSignalProtectionPair(peers)
        val input = sampleWebRtcSignal(pair.sourcePeer, pair.targetPeer)
            .copy(kind = WebRtcSignalKind.REFUSAL, payload = ByteArray(0))
        val content = pair.sender.seal(input)
        val opened = pair.receiver.open(content, SignalHeader.of(input), pair.sourcePeer, pair.targetPeer)
        assertEquals(WebRtcSignalKind.REFUSAL, opened.kind)
        assertContentEquals(ByteArray(0), opened.payload)
    }

    @Test
    fun open_tamperedContent_fails() = runTest {
        val pair = sampleSignalProtectionPair(peers)
        val input = sampleWebRtcSignal(pair.sourcePeer, pair.targetPeer)
        val content = pair.sender.seal(input)
        val tampered = content.copyOf().also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte()
        }
        assertFailsWith<ProtectionException> {
            pair.receiver.open(tampered, SignalHeader.of(input), pair.sourcePeer, pair.targetPeer)
        }
    }

    @Test
    fun open_sameContentTwice_secondIsDuplicate() = runTest {
        val pair = sampleSignalProtectionPair(peers)
        val input = sampleWebRtcSignal(pair.sourcePeer, pair.targetPeer)
        val content = pair.sender.seal(input)
        val opened = pair.receiver.open(content, SignalHeader.of(input), pair.sourcePeer, pair.targetPeer)
        assertContentEquals(input.payload, opened.payload)
        val duplicate = assertFailsWith<ProtectionException.Duplicate> {
            pair.receiver.open(content, SignalHeader.of(input), pair.sourcePeer, pair.targetPeer)
        }
        assertEquals(ProtectionDisposition.PERMANENT, duplicate.disposition)
        assertEquals(ProtectionReason.DUPLICATE, duplicate.reason)
    }

    @Test
    fun open_kindAndSessionsComeFromHeader_notContent() = runTest {
        val pair = sampleSignalProtectionPair(peers)
        val input = sampleWebRtcSignal(pair.sourcePeer, pair.targetPeer)
        val content = pair.sender.seal(input)
        // The kind and the sessions ride the routing header: opening the same frame under another header yields
        // that header's values with the same payload.
        val other = SignalHeader(WebRtcSignalKind.ICE, WebRtcSessionId.next(), targetSession = null)
        val opened = pair.receiver.open(content, other, pair.sourcePeer, pair.targetPeer)
        assertEquals(WebRtcSignalKind.ICE, opened.kind)
        assertEquals(other.sourceSession, opened.sourceSession)
        assertNull(opened.targetSession)
        assertContentEquals(input.payload, opened.payload)
    }
}
