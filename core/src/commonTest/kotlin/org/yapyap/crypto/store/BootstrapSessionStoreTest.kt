package org.yapyap.crypto.store

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.protocol.PeerId
import org.yapyap.testfixtures.InMemoryKeyStore
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes

class BootstrapSessionStoreTest {

    private fun store() = BootstrapSessionStore(InMemoryKeyStore())

    @Test
    fun emptyStore_readsAsNoSession_gateClosed() = runTest {
        val store = store()

        assertNull(store.session())
        assertNull(store.introKey())
    }

    @Test
    fun setActiveSecret_roundTripsSecretAndDeadline() = runTest {
        val store = store()
        val secret = ByteArray(32) { it.toByte() }
        val deadline = epochSeconds(10_000L) + 5.minutes

        store.setActiveSecret(secret, deadline)

        val session = store.session()
        assertContentEquals(secret, session?.secret)
        assertEquals(deadline, session?.deadline)
        assertContentEquals(secret, store.introKey())
    }

    @Test
    fun update_changesOnlyWhatItIsTold() = runTest {
        val store = store()
        val secret = ByteArray(32) { 3 }
        store.setActiveSecret(secret, epochSeconds(10_000L))
        val extended = epochSeconds(20_000L)

        store.update { it.copy(deadline = extended, progress = BootstrapProgress.Syncing) }

        assertEquals(BootstrapSession(secret, extended, BootstrapProgress.Syncing), store.session())
    }

    @Test
    fun update_noSession_isNoOp() = runTest {
        val store = store()

        store.update { it.copy(deadline = epochSeconds(10_000L)) }

        assertNull(store.session())
    }

    @Test
    fun burn_clearsSessionAndGate() = runTest {
        val store = store()
        store.setActiveSecret(ByteArray(32) { 3 }, epochSeconds(10_000L))

        store.burn()

        assertNull(store.session())
        assertNull(store.introKey())
    }

    @Test
    fun corruptEntry_readsAsAbsent_andIsRepaired() = runTest {
        val keyStore = InMemoryKeyStore()
        val store = BootstrapSessionStore(keyStore)
        // A bare pre-deadline-era secret (no magic prefix): stale by construction, must fail
        // closed instead of parsing as a garbage deadline.
        keyStore.putKey(
            KeySlot.BootstrapSession,
            ByteArray(32) { 9 },
        )

        assertNull(store.session())
        assertNull(keyStore.getKey(KeySlot.BootstrapSession))
        assertNull(store.introKey())

        val fresh = ByteArray(32) { 4 }
        store.setActiveSecret(fresh, epochSeconds(10_000L))
        assertContentEquals(fresh, store.introKey())
    }

    @Test
    fun codec_roundTrip_isExact_atEveryStep() {
        val steps = listOf(
            BootstrapProgress.AwaitingIntro,
            BootstrapProgress.RequestSent(PeerId("recovery-responder")),
            BootstrapProgress.RequestDelivered,
            BootstrapProgress.Syncing,
        )
        for (progress in steps) {
            val session = BootstrapSession(ByteArray(32) { (it * 7).toByte() }, epochSeconds(1_700_000_000L), progress)

            assertEquals(session, BootstrapSessionStore.decodeSession(BootstrapSessionStore.encodeSession(session)))
        }
    }

    @Test
    fun decode_entryWithoutProgress_awaitsTheIntro() {
        val secret = ByteArray(32) { (it * 7).toByte() }
        val deadline = epochSeconds(1_700_000_000L)
        // As v0.4.3 and older wrote it: magic, big-endian epoch milliseconds, secret.
        val millis = deadline.toEpochMilliseconds()
        val old = "YBBS".encodeToByteArray() + ByteArray(8) { (millis ushr (56 - it * 8)).toByte() } + secret

        assertEquals(
            BootstrapSession(secret, deadline, BootstrapProgress.AwaitingIntro),
            BootstrapSessionStore.decodeSession(old),
        )
    }

    @Test
    fun decode_truncatedOrUnknownProgress_isCorrupt() {
        val secret = ByteArray(32) { 5 }
        val whole = BootstrapSessionStore.encodeSession(
            BootstrapSession(secret, epochSeconds(10_000L), BootstrapProgress.RequestSent(PeerId("responder"))),
        )
        for (size in 0..whole.size - secret.size) {
            assertNull(BootstrapSessionStore.decodeSession(whole.copyOf(size)), "cut to $size bytes")
        }
        val unknown = whole.copyOf().also { it[12] = 9 }
        assertNull(BootstrapSessionStore.decodeSession(unknown))
    }
}
