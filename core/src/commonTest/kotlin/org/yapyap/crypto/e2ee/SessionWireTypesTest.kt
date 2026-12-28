package org.yapyap.crypto.e2ee

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.session.DoubleRatchetSession
import org.yapyap.crypto.e2ee.session.RatchetInnerPlaintext
import org.yapyap.crypto.e2ee.session.SessionWireFrame
import org.yapyap.crypto.e2ee.session.X3dhMode
import org.yapyap.crypto.e2ee.session.X3dhWireInfo
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SessionWireTypesTest {

    private val crypto = DefaultCryptoProvider()
    private val codec = testCryptoWireCodec()

    @Test
    fun sessionWireFrame_encodeDecode_roundTrip() = runTest {
        val ratchet = DoubleRatchetSession.createInitiator(crypto, ratchetBootstraps(crypto).initiator)
            .encrypt(byteArrayOf(1, 2, 3))
        val wire = X3dhWireInfo(
            ephemeralPublicKey = byteArrayOf(1, 2, 3),
            signedPreKeyId = "spk-1",
            mode = X3dhMode.THREE_DH,
        )
        for (handshake in listOf(wire, null)) {
            val case = "handshake=$handshake"
            val original = SessionWireFrame(outerHandshake = handshake, ratchet = ratchet)

            val decoded = codec.decodeSessionWireFrame(codec.encode(original))

            assertEquals(original.sessionGeneration, decoded.sessionGeneration, case)
            assertContentEquals(ratchet.body, decoded.ratchet.body, case)
            if (handshake == null) {
                assertNull(decoded.outerHandshake, case)
            } else {
                val opened = assertNotNull(decoded.outerHandshake, case)
                assertContentEquals(handshake.ephemeralPublicKey, opened.ephemeralPublicKey)
                assertEquals(handshake.sessionGeneration, opened.sessionGeneration)
            }
        }
    }

    @Test
    fun innerPlaintext_application_roundTrip() {
        val original = RatchetInnerPlaintext.Payload(byteArrayOf(9, 8, 7))

        val decoded = codec.decodeRatchetInnerPlaintext(codec.encode(original))

        assertContentEquals(original.bytes, assertIs<RatchetInnerPlaintext.Payload>(decoded).bytes)
    }
}
