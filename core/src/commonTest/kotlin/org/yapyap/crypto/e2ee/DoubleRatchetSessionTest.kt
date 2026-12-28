package org.yapyap.crypto.e2ee

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.session.DoubleRatchetSession
import org.yapyap.crypto.e2ee.session.RatchetBootstrap
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DoubleRatchetSessionTest {

    private val crypto = DefaultCryptoProvider()

    @Test
    fun encryptDecrypt_bidirectional_afterBobReplies() = runTest {
        val (alice, bob) = sessions()

        val a1 = alice.encrypt(byteArrayOf(1))
        assertContentEquals(byteArrayOf(1), bob.decrypt(a1))

        val b1 = bob.encrypt(byteArrayOf(2))
        val a2 = alice.encrypt(byteArrayOf(3))

        assertContentEquals(byteArrayOf(2), alice.decrypt(b1))
        assertContentEquals(byteArrayOf(3), bob.decrypt(a2))
    }

    @Test
    fun decrypt_outOfOrderMessages_usesSkippedKeys() = runTest {
        val (alice, bob) = sessions()

        val m0 = alice.encrypt("m0".encodeToByteArray())
        val m1 = alice.encrypt("m1".encodeToByteArray())
        val m2 = alice.encrypt("m2".encodeToByteArray())

        assertContentEquals("m2".encodeToByteArray(), bob.decrypt(m2))
        assertContentEquals("m0".encodeToByteArray(), bob.decrypt(m0))
        assertContentEquals("m1".encodeToByteArray(), bob.decrypt(m1))
    }

    @Test
    fun ratchetCiphertext_encodeDecode_roundTrip() = runTest {
        val (alice, bob) = sessions()

        val frame = alice.encrypt(byteArrayOf(42))
        val codec = testCryptoWireCodec()
        val encoded = codec.encode(frame)
        val decoded = codec.decodeRatchetCiphertext(encoded)
        assertContentEquals(byteArrayOf(42), bob.decrypt(decoded))
    }

    @Test
    fun snapshot_restore_preservesDecryptCapability() = runTest {
        val (alice, bob) = sessions()

        val first = alice.encrypt(byteArrayOf(7))
        bob.decrypt(first)

        val restoredBob = DoubleRatchetSession.fromState(crypto, bob.snapshot())
        val second = alice.encrypt(byteArrayOf(8))
        assertContentEquals(byteArrayOf(8), restoredBob.decrypt(second))
    }

    @Test
    fun firstEncrypt_ratchetHeader_matchesX3dhEphemeral() = runTest {
        val bootstraps = ratchetBootstraps(crypto)
        val alice = DoubleRatchetSession.createInitiator(crypto, bootstraps.initiator)
        val bob = DoubleRatchetSession.createResponder(crypto, bootstraps.responder)

        val frame = alice.encrypt("signal-aligned".encodeToByteArray())
        assertContentEquals(bootstraps.ephemeralPublicKey, frame.dhPublicKey)
        assertContentEquals("signal-aligned".encodeToByteArray(), bob.decrypt(frame))
    }

    @Test
    fun createInitiator_requiresRemoteDhPublicKey() = runTest {
        assertFailsWith<IllegalStateException> {
            DoubleRatchetSession.createInitiator(
                crypto,
                RatchetBootstrap(sharedSecret = crypto.randomBytes(32)),
            )
        }
    }

    @Test
    fun decrypt_rejectsExcessiveSkipGap() = runTest {
        val (alice, bob) = sessions()

        val first = alice.encrypt(byteArrayOf(1))
        bob.decrypt(first)

        val forged = first.copy(messageNumber = first.messageNumber + 300)
        assertFailsWith<CryptoSessionException.MessageSkipExceeded> {
            bob.decrypt(forged)
        }
    }

    @Test
    fun decrypt_rejectsTamperedMessageNumber() = runTest {
        val (alice, bob) = sessions()

        val frame = alice.encrypt(byteArrayOf(1))
        val tampered = frame.copy(messageNumber = frame.messageNumber + 1)

        assertFailsWith<Exception> {
            bob.decrypt(tampered)
        }
    }

    @Test
    fun decrypt_rejectsTamperedDhPublicKey() = runTest {
        val (alice, bob) = sessions()

        val frame = alice.encrypt(byteArrayOf(1))
        val tamperedDh = frame.dhPublicKey.copyOf().also {
            it[0] = (it[0].toInt() xor 0xff).toByte()
        }
        val tampered = frame.copy(dhPublicKey = tamperedDh)

        assertFailsWith<Exception> {
            bob.decrypt(tampered)
        }
    }

    @Test
    fun decrypt_rejectsTamperedPreviousChainLength() = runTest {
        val (alice, bob) = sessions()

        val frame = alice.encrypt(byteArrayOf(1))
        val tampered = frame.copy(previousChainLength = frame.previousChainLength + 1)

        assertFailsWith<Exception> {
            bob.decrypt(tampered)
        }
    }

    @Test
    fun decrypt_outOfOrder_rejectsTamperedHeaderOnSkippedMessage() = runTest {
        val (alice, bob) = sessions()

        val m0 = alice.encrypt("m0".encodeToByteArray())
        alice.encrypt("m1".encodeToByteArray()) // advance send chain

        // Process a later message first so m0 is stored as a skipped key.
        val m2 = alice.encrypt("m2".encodeToByteArray())
        bob.decrypt(m2)

        val tamperedM0 = m0.copy(messageNumber = m0.messageNumber + 1)

        assertFailsWith<Exception> {
            bob.decrypt(tamperedM0)
        }
    }

    @Test
    fun decrypt_lateMessageOnSupersededDhChain_usesSkippedKey() = runTest {
        val (alice, bob) = sessions()

        val m0 = alice.encrypt("m0".encodeToByteArray())
        val m1 = alice.encrypt("m1".encodeToByteArray())
        val m2 = alice.encrypt("m2".encodeToByteArray())
        val oldDh = m0.dhPublicKey.copyOf()

        bob.decrypt(m2)
        val bobReply = bob.encrypt(byteArrayOf(99))
        alice.decrypt(bobReply)
        bob.decrypt(alice.encrypt("m3".encodeToByteArray()))

        assertContentEquals("m0".encodeToByteArray(), bob.decrypt(m0))
        assertContentEquals("m1".encodeToByteArray(), bob.decrypt(m1))
        assertTrue(bob.snapshot().skippedMessageKeys.keys.none { it.dhPublicKey.contentEquals(oldDh) })
    }

    @Test
    fun decrypt_orphanOnSupersededDhChain_failsWithoutSkippedKey() = runTest {
        val (alice, bob) = sessions()

        val m0 = alice.encrypt(byteArrayOf(1))
        alice.encrypt(byteArrayOf(2))
        val m2 = alice.encrypt(byteArrayOf(3))

        bob.decrypt(m2)
        val bobReply = bob.encrypt(byteArrayOf(4))
        alice.decrypt(bobReply)
        bob.decrypt(alice.encrypt(byteArrayOf(5)))

        val orphan = m0.copy(messageNumber = m0.messageNumber + 50)
        assertFailsWith<CryptoSessionException.SupersededDhChain> {
            bob.decrypt(orphan)
        }
    }

    @Test
    fun decrypt_replayAlreadyDecryptedMessage_rejectsWithoutStateMutation() = runTest {
        val (alice, bob) = sessions()

        val frame = alice.encrypt(byteArrayOf(1))
        bob.decrypt(frame)

        val before = bob.snapshot()
        assertFailsWith<CryptoSessionException.Replay> {
            bob.decrypt(frame)
        }
        assertEquals(before.recvMessageNumber, bob.snapshot().recvMessageNumber)
        assertEquals(before.sendMessageNumber, bob.snapshot().sendMessageNumber)
    }

    @Test
    fun decrypt_tamperedBodyOnSkippedMessage_preservesStateAndRetries() = runTest {
        val (alice, bob) = sessions()

        val m0 = alice.encrypt("m0".encodeToByteArray())
        alice.encrypt("m1".encodeToByteArray())
        val m2 = alice.encrypt("m2".encodeToByteArray())
        bob.decrypt(m2)

        val before = bob.snapshot()
        val tamperedBody = m0.body.copyOf().also {
            it[it.lastIndex] = (it.last().toInt() xor 0xff).toByte()
        }
        val tampered = m0.copy(body = tamperedBody)

        assertFailsWith<Exception> {
            bob.decrypt(tampered)
        }
        assertEquals(before.recvMessageNumber, bob.snapshot().recvMessageNumber)
        assertEquals(before.skippedMessageKeys.size, bob.snapshot().skippedMessageKeys.size)

        assertContentEquals("m0".encodeToByteArray(), bob.decrypt(m0))
    }

    @Test
    fun decrypt_tamperedBodyInOrder_preservesState() = runTest {
        val (alice, bob) = sessions()

        val frame = alice.encrypt(byteArrayOf(1))
        val before = bob.snapshot()
        val tamperedBody = frame.body.copyOf().also {
            it[it.lastIndex] = (it.last().toInt() xor 0xff).toByte()
        }

        assertFailsWith<Exception> {
            bob.decrypt(frame.copy(body = tamperedBody))
        }
        assertEquals(before.recvMessageNumber, bob.snapshot().recvMessageNumber)
        assertEquals(before.sendMessageNumber, bob.snapshot().sendMessageNumber)
    }

    @Test
    fun snapshot_restore_preservesSupersededDhSkippedKeys() = runTest {
        val (alice, bob) = sessions()

        val m0 = alice.encrypt("m0".encodeToByteArray())
        alice.encrypt("m1".encodeToByteArray())
        val m2 = alice.encrypt("m2".encodeToByteArray())

        bob.decrypt(m2)
        val bobReply = bob.encrypt(byteArrayOf(7))
        alice.decrypt(bobReply)
        bob.decrypt(alice.encrypt("m3".encodeToByteArray()))

        val snap = bob.snapshot()
        assertTrue(
            snap.skippedMessageKeys.keys.any {
                it.isSupersededDhMarker && it.dhPublicKey.contentEquals(m0.dhPublicKey)
            },
        )
        val restored = DoubleRatchetSession.fromState(crypto, snap)
        assertContentEquals("m0".encodeToByteArray(), restored.decrypt(m0))
    }

    /** Alice, who starts the conversation, and Bob. */
    private suspend fun sessions(): Pair<DoubleRatchetSession, DoubleRatchetSession> {
        val bootstraps = ratchetBootstraps(crypto)
        return DoubleRatchetSession.createInitiator(crypto, bootstraps.initiator) to
            DoubleRatchetSession.createResponder(crypto, bootstraps.responder)
    }
}
