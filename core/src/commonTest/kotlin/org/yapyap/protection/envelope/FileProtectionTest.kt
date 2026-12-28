package org.yapyap.protection.envelope

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.e2ee.CryptoPeers
import org.yapyap.protection.ProtectionDisposition
import org.yapyap.protection.ProtectionException
import org.yapyap.protection.ProtectionReason
import org.yapyap.protection.sampleFileProtectionPair
import org.yapyap.protocol.ContentId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.envelopes.ByteRange
import org.yapyap.protocol.envelopes.FileRequest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileProtectionTest {

    private val peers = CryptoPeers()
    private val crypto = peers.crypto

    @AfterTest
    fun closePeers() = peers.close()

    private fun sampleRequest(): FileRequest =
        FileRequest(
            fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
            contiguousBytes = 512L,
            missingRanges = listOf(ByteRange(1024L, 2048L)),
        )

    private suspend fun sampleSealId(label: String = "test-seal"): ContentId =
        ContentId(crypto.sha256(label.encodeToByteArray()))

    @Test
    fun seal_openSeal_roundTrip() = runTest {
        val pair = sampleFileProtectionPair(peers)
        val key = pair.sender.generateSealKey()
        val seal = org.yapyap.protection.sampleFileSeal(key)
        val sealed = pair.sender.seal(seal, pair.targetPeer)
        val opened = pair.receiver.openSeal(sealed, pair.sourcePeer)
        assertContentEquals(seal.encode(), opened.encode())
        assertEquals(seal.manifest.fileId, opened.manifest.fileId)
        assertEquals(seal.manifest.fileName, opened.manifest.fileName)
        assertEquals(seal.key, opened.key)
    }

    @Test
    fun openSeal_sameContentTwice_secondIsDuplicate() = runTest {
        val pair = sampleFileProtectionPair(peers)
        val sealed = pair.sender.seal(
            org.yapyap.protection.sampleFileSeal(pair.sender.generateSealKey()),
            pair.targetPeer,
        )
        pair.receiver.openSeal(sealed, pair.sourcePeer)
        val duplicate = assertFailsWith<ProtectionException.Duplicate> {
            pair.receiver.openSeal(sealed, pair.sourcePeer)
        }
        assertEquals(ProtectionDisposition.PERMANENT, duplicate.disposition)
        assertEquals(ProtectionReason.DUPLICATE, duplicate.reason)
    }

    @Test
    fun openSeal_tamperedContent_fails() = runTest {
        val pair = sampleFileProtectionPair(peers)
        val sealed = pair.sender.seal(
            org.yapyap.protection.sampleFileSeal(pair.sender.generateSealKey()),
            pair.targetPeer,
        )
        val tampered = sealed.copyOf().also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte()
        }
        assertFailsWith<ProtectionException> {
            pair.receiver.openSeal(tampered, pair.sourcePeer)
        }
    }

    @Test
    fun request_sealOpen_roundTrip() = runTest {
        val pair = sampleFileProtectionPair(peers)
        val request = sampleRequest()
        val sealed = pair.sender.sealRequest(request, pair.targetPeer)
        // The fileId never travels in clear: the sealed REQUEST is a ratchet frame.
        assertFalse(sealed.decodeToString().contains(request.fileId.value))
        assertEquals(request, pair.receiver.openRequest(sealed, pair.sourcePeer))
    }

    @Test
    fun request_openTwice_secondIsDuplicate() = runTest {
        val pair = sampleFileProtectionPair(peers)
        val sealed = pair.sender.sealRequest(sampleRequest(), pair.targetPeer)
        assertEquals(sampleRequest(), pair.receiver.openRequest(sealed, pair.sourcePeer))
        assertFailsWith<ProtectionException.Duplicate> {
            pair.receiver.openRequest(sealed, pair.sourcePeer)
        }
    }

    @Test
    fun request_tamperedContent_fails() = runTest {
        val pair = sampleFileProtectionPair(peers)
        val sealed = pair.sender.sealRequest(sampleRequest(), pair.targetPeer)
        val tampered = sealed.copyOf().also {
            it[0] = (it[0].toInt() xor 0xff).toByte()
        }
        assertFailsWith<ProtectionException> {
            pair.receiver.openRequest(tampered, pair.sourcePeer)
        }
    }

    @Test
    fun chunk_encryptDecrypt_roundTrip() = runTest {
        val pair = sampleFileProtectionPair(peers)
        val key = pair.sender.generateSealKey()
        val sealId = sampleSealId()
        val plaintext = "chunk-bytes".encodeToByteArray()
        val ciphertext = pair.sender.encryptChunk(sealId, key, 0L, plaintext)
        assertContentEquals(
            plaintext,
            pair.receiver.decryptChunk(sealId, key, 0L, ciphertext),
        )
    }

    @Test
    fun chunk_aadBinding_wrongSealOffsetOrLengthFails() = runTest {
        val pair = sampleFileProtectionPair(peers)
        val key = pair.sender.generateSealKey()
        val sealId = sampleSealId("seal-a")
        val otherSealId = sampleSealId("seal-b")
        val ciphertext = pair.sender.encryptChunk(sealId, key, 0L, "chunk-bytes".encodeToByteArray())
        // Another seal: the seal id is in the AAD.
        assertFailsWith<ProtectionException> {
            pair.receiver.decryptChunk(otherSealId, key, 0L, ciphertext)
        }
        // Another offset: placement comes from what decrypts, never from a public header.
        assertFailsWith<ProtectionException> {
            pair.receiver.decryptChunk(sealId, key, 1024L, ciphertext)
        }
        // Another length: truncating the ciphertext changes the AAD length.
        assertFailsWith<ProtectionException> {
            pair.receiver.decryptChunk(sealId, key, 0L, ciphertext.copyOf(ciphertext.size - 1))
        }
    }

    @Test
    fun chunk_samePlaintextSameSealTwice_givesDifferentCiphertext() = runTest {
        val pair = sampleFileProtectionPair(peers)
        val key = pair.sender.generateSealKey()
        val sealId = sampleSealId()
        val plaintext = "same-bytes".encodeToByteArray()
        val first = pair.sender.encryptChunk(sealId, key, 0L, plaintext)
        val second = pair.sender.encryptChunk(sealId, key, 0L, plaintext)
        assertTrue(!first.contentEquals(second), "library-managed IV must randomize ciphertext")
    }

    @Test
    fun seal_invalidFileName_throws() = runTest {
        val pair = sampleFileProtectionPair(peers)
        val key = pair.sender.generateSealKey()
        assertFailsWith<IllegalArgumentException> {
            val valid = org.yapyap.protection.sampleFileSeal(key)
            org.yapyap.protocol.envelopes.FileSeal(valid.manifest.copy(fileName = ""), valid.key)
        }
    }

    @Test
    fun sealedOffer_decryptsAfterSessionSupersedeWithinRetention() = runTest {
        val (sender, receiver) = peers.pair()
        val senderProtection = RatchetFileProtection(RatchetSealer(sender.manager), crypto)
        val receiverProtection = RatchetFileProtection(RatchetSealer(receiver.manager), crypto)
        // Session alive both ways, then seal under it.
        receiver.receive(sender, sender.send(receiver))
        sender.receive(receiver, receiver.send(sender))
        val seal = org.yapyap.protection.sampleFileSeal(senderProtection.generateSealKey())
        val sealed = senderProtection.seal(seal, receiver.id)
        // The receiver's session is superseded, like a seal held past a rotation.
        receiver.supersede(sender, SessionRole.RESPONDER, generation = 1, at = 0)
        assertEquals(SessionStatus.SUPERSEDED, receiver.sessions(sender).single().meta.status)
        // Still decryptable within retention.
        val opened = receiverProtection.openSeal(sealed, sender.id)
        assertContentEquals(seal.encode(), opened.encode())
    }
}
