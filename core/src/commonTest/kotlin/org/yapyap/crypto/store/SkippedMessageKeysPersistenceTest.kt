package org.yapyap.crypto.store

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.CryptoSessionException
import org.yapyap.crypto.e2ee.session.CryptoSessionMeta
import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.CryptoWireLimits
import org.yapyap.crypto.e2ee.session.DoubleRatchetSession
import org.yapyap.crypto.e2ee.session.RatchetBootstrap
import org.yapyap.crypto.e2ee.session.RatchetCiphertext
import org.yapyap.crypto.e2ee.session.RatchetSessionState
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.X3dhMode
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.FixtureAccountId
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.persistence.FixtureRemotePeerId
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.persistence.seedLocalAccountAndDevice
import org.yapyap.persistence.seedPeerDevice
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The ratchet's skipped message keys over a real store: the receiver is reloaded for every message, as in the app. */
class SkippedMessageKeysPersistenceTest {

    private val crypto = DefaultCryptoProvider()
    private val connection: DatabaseConnection = openMemoryDatabase()
    private val store = DefaultCryptoSessionStore(connection.database)

    @AfterTest
    fun closeDb() {
        connection.driver.close()
    }

    @Test
    fun decryptAndSave_lossesSpreadOverTwoChains_keepsEveryKey() = runTest {
        val sender = startConversation()

        val firstLost = loseThenDeliver(sender, lost = 150)
        turn(sender)
        val secondLost = loseThenDeliver(sender, lost = 150)

        assertOpensAll(firstLost + secondLost)
        assertTrue(storedState().skippedMessageKeys.isEmpty())
    }

    @Test
    fun decryptAndSave_largestSkipThenNewChain_keepsEveryKey() = runTest {
        val sender = startConversation()

        val lost = loseThenDeliver(sender, lost = CryptoWireLimits.MAX_SKIP_PER_CHAIN_STEP)
        turn(sender)
        receive(sender.encrypt(PLAINTEXT))

        assertOpensAll(lost)
    }

    @Test
    fun decryptAndSave_longConversationWithoutLosses_storesNothing() = runTest {
        val sender = startConversation()

        repeat(300) {
            assertContentEquals(PLAINTEXT, receive(sender.encrypt(PLAINTEXT)))
            turn(sender)
        }

        assertTrue(storedState().skippedMessageKeys.isEmpty())
    }

    @Test
    fun decryptAndSave_lossesBeyondTheTotal_dropsTheOldestKeysOnly() = runTest {
        val sender = startConversation()

        val lostByChain = List(4) {
            loseThenDeliver(sender, lost = 200).also { turn(sender) }
        }

        assertEquals(CryptoWireLimits.MAX_SKIPPED_KEYS_COUNT, storedState().skippedMessageKeys.size)
        // The first chain is gone, and what is left of the second is its newest messages.
        val dropped = lostByChain[0] + lostByChain[1].first()
        assertFailsWith<CryptoSessionException> { receive(dropped.first()) }
        val loaded = load()
        dropped.forEach { assertFailsWith<CryptoSessionException> { loaded.decrypt(it) } }
        assertOpensAll(listOf(lostByChain[1].last()) + lostByChain[2] + lostByChain[3])
        // An opened message stays opened, and the session goes on.
        assertFailsWith<CryptoSessionException> { receive(lostByChain[3].last()) }
        assertContentEquals(PLAINTEXT, receive(sender.encrypt(PLAINTEXT)))
    }

    /**
     * Opens every frame. The first and the last go through the store on their own, as a frame does in the app; the ones
     * between share one loaded session, since writing several hundred keys back after each takes seconds.
     */
    private suspend fun assertOpensAll(frames: List<RatchetCiphertext>) {
        assertContentEquals(PLAINTEXT, receive(frames.first()))
        val receiver = load()
        frames.subList(1, frames.lastIndex).forEach { assertContentEquals(PLAINTEXT, receiver.decrypt(it)) }
        save(receiver)
        assertContentEquals(PLAINTEXT, receive(frames.last()))
    }

    private suspend fun startConversation(): DoubleRatchetSession {
        seedLocalAccountAndDevice(connection.database, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(connection.database, FixtureAccountId, FixtureRemotePeerId)
        val sharedSecret = crypto.randomBytes(32)
        val receiverKeys = crypto.generateEncryptionKeyPair()
        val receiver = DoubleRatchetSession.createResponder(
            crypto,
            RatchetBootstrap(
                sharedSecret = sharedSecret,
                localDhPrivateKey = receiverKeys.privateKey.bytes,
                localDhPublicKey = receiverKeys.publicKey.bytes,
            ),
        )
        save(receiver)
        return DoubleRatchetSession.createInitiator(
            crypto,
            RatchetBootstrap(sharedSecret = sharedSecret, remoteDhPublicKey = receiverKeys.publicKey.bytes),
        )
    }

    /** Sends [lost] messages that do not arrive and one that does; returns the lost ones. */
    private suspend fun loseThenDeliver(sender: DoubleRatchetSession, lost: Int): List<RatchetCiphertext> {
        val frames = List(lost) { sender.encrypt(PLAINTEXT) }
        assertContentEquals(PLAINTEXT, receive(sender.encrypt(PLAINTEXT)))
        return frames
    }

    /** The receiver replies, so the sender's next message starts a new chain. */
    private suspend fun turn(sender: DoubleRatchetSession) {
        val receiver = load()
        val reply = receiver.encrypt(PLAINTEXT)
        save(receiver)
        sender.decrypt(reply)
    }

    private suspend fun receive(frame: RatchetCiphertext): ByteArray {
        val receiver = load()
        val plaintext = receiver.decrypt(frame)
        save(receiver)
        return plaintext
    }

    private suspend fun load(): DoubleRatchetSession = DoubleRatchetSession.fromState(crypto, storedState())

    private suspend fun storedState(): RatchetSessionState =
        store.loadSessions(FixtureRemotePeerId).single().ratchetState

    private suspend fun save(session: DoubleRatchetSession) {
        store.save(
            CryptoSessionRecord(
                peerDeviceId = FixtureRemotePeerId,
                ratchetState = session.snapshot(),
                meta = CryptoSessionMeta(
                    role = SessionRole.RESPONDER,
                    x3dhMode = X3dhMode.THREE_DH,
                    handshakeSpkId = "spk-fixture",
                    createdAt = epochSeconds(1_000L),
                    updatedAt = epochSeconds(1_000L),
                ),
                canonical = true,
            ),
        )
    }

    private companion object {
        val PLAINTEXT = "hello".encodeToByteArray()
    }
}
