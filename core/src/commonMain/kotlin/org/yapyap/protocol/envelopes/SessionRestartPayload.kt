package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.MessagePayloadFamily
import kotlin.uuid.Uuid

/**
 * Says nothing itself: it is sent to a device whose content we could no longer open, because the ratchet frame it is
 * sealed in carries the handshake of our new session (docs/modules/e2ee.md "Recovering a broken session"). The receiver
 * has switched to that session by the time it reads this. A version that does not know the family has too: it refuses
 * the payload only after opening the frame.
 */
internal class SessionRestartPayload : MessagePayload {
    override val family: MessagePayloadFamily get() = MessagePayloadFamily.SESSION_RESTART
    override val contentId: Uuid = Uuid.random()

    override fun encode(): ByteArray = ByteWriter(1).apply { writeByte(family.wireValue.toInt()) }.toByteArray()

    companion object {
        /** Anything after the family byte is a later version's and ignored. */
        fun decode(bytes: ByteArray): SessionRestartPayload {
            require(MessagePayloadFamily.fromWireValue(ByteReader(bytes).readByte()) == MessagePayloadFamily.SESSION_RESTART) {
                "Expected SESSION_RESTART payload family"
            }
            return SessionRestartPayload()
        }
    }
}
