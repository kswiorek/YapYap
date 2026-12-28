package org.yapyap.protection.envelope

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.CryptoSessionException
import org.yapyap.crypto.e2ee.CryptoPeers
import org.yapyap.protection.ProtectionDisposition
import org.yapyap.protection.ProtectionException
import org.yapyap.protection.ProtectionReason
import org.yapyap.protection.sampleMessageProtectionPair
import org.yapyap.protection.sampleTextPayload
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MessageProtectionTest {

    private val peers = CryptoPeers()

    @AfterTest
    fun closePeers() = peers.close()

    @Test
    fun seal_open_roundTrip() = runTest {
        val pair = sampleMessageProtectionPair(peers)
        val payload = sampleTextPayload()
        val content = pair.sender.seal(payload, pair.targetPeer)
        val opened = pair.receiver.open(content, pair.sourcePeer)
        assertEquals(payload, opened)
    }

    @Test
    fun open_tamperedContent_failsAuthentication() = runTest {
        val pair = sampleMessageProtectionPair(peers)
        val content = pair.sender.seal(sampleTextPayload(), pair.targetPeer)
        val tampered = content.copyOf().also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte()
        }
        assertFailsWith<ProtectionException> {
            pair.receiver.open(tampered, pair.sourcePeer)
        }
    }

    @Test
    fun open_sameContentTwice_secondIsDuplicate() = runTest {
        val pair = sampleMessageProtectionPair(peers)
        val payload = sampleTextPayload()
        val content = pair.sender.seal(payload, pair.targetPeer)
        assertEquals(payload, pair.receiver.open(content, pair.sourcePeer))
        val duplicate = assertFailsWith<ProtectionException.Duplicate> {
            pair.receiver.open(content, pair.sourcePeer)
        }
        assertEquals(ProtectionDisposition.PERMANENT, duplicate.disposition)
        assertEquals(ProtectionReason.DUPLICATE, duplicate.reason)
    }

    /** The ratchet can't tell this from a session gone wrong: routing knows the content by its id. */
    @Test
    fun open_sameContentAgainAfterTheRatchetMovedOn_isDeferredAsNotOpenable() = runTest {
        val pair = sampleMessageProtectionPair(peers)
        val payload = sampleTextPayload()
        suspend fun fromSender() = pair.sender.seal(payload, pair.targetPeer)
            .also { assertEquals(payload, pair.receiver.open(it, pair.sourcePeer)) }

        suspend fun fromReceiver() = pair.receiver.seal(payload, pair.sourcePeer)
            .also { assertEquals(payload, pair.sender.open(it, pair.targetPeer)) }

        fromSender()
        fromReceiver()
        // Sent after a reply, so it carries no handshake any more.
        val content = fromSender()
        fromReceiver()
        fromSender()

        val failure = assertFailsWith<ProtectionException.SessionNotReady> {
            pair.receiver.open(content, pair.sourcePeer)
        }
        assertIs<CryptoSessionException.SessionCannotOpen>(failure.cause)
    }

    @Test
    fun open_garbageContent_fails() = runTest {
        val pair = sampleMessageProtectionPair(peers)
        assertFailsWith<ProtectionException> {
            pair.receiver.open(byteArrayOf(1, 2, 3, 4), pair.sourcePeer)
        }
    }

    @Test
    fun sealedBytes_carryNoPlaintext() = runTest {
        val pair = sampleMessageProtectionPair(peers)
        val payload = sampleTextPayload()
        val content = pair.sender.seal(payload, pair.targetPeer)
        assertContentEquals(payload.encode(), pair.receiver.open(content, pair.sourcePeer).encode())
        // The ratchet frame must not contain the cleartext message.
        val textBytes = payload.text.encodeToByteArray()
        assertTrue(
            !content.toList().windowed(textBytes.size).any { it == textBytes.toList() },
            "sealed content must not contain the plaintext",
        )
    }
}
