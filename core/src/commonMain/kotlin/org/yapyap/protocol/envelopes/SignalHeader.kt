package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.PeerId
import kotlin.uuid.Uuid

/**
 * The SIGNAL family's routing header: the signal's [kind] and the sessions it is between ([WebRtcSignal]).
 * Signals are always direct (one hop), and the content is the ratchet frame carrying the signal's payload.
 *
 * The header ends in an optional [WireExtensions] block, left out when empty, so a later field is a new tag that
 * this version reads past. A signal is never forwarded or re-encoded, so the tags it does not know are dropped.
 */
internal data class SignalHeader(
    val kind: WebRtcSignalKind,
    val sourceSession: WebRtcSessionId,
    val targetSession: WebRtcSessionId?,
) {
    fun encode(): ByteArray {
        val writer = ByteWriter(1 + Uuid.SIZE_BYTES + 1 + Uuid.SIZE_BYTES)
        writer.writeByte(kind.wireValue)
        writer.writeUuid(sourceSession.value)
        writer.writeNullableUuid(targetSession?.value)
        WireExtensions.writeTrailing(writer, emptyList(), emptyList())
        return writer.toByteArray()
    }

    /** The signal this header heads, with its opened [payload]. */
    fun signal(source: PeerId, target: PeerId, payload: ByteArray): WebRtcSignal =
        WebRtcSignal(kind, source, target, sourceSession, targetSession, payload)

    fun observableValues(): Map<String, Any?> = mapOf(
        Fields.KIND to kind,
        Fields.SOURCE_SESSION to sourceSession,
        Fields.TARGET_SESSION to targetSession,
    )

    companion object {
        object Fields {
            const val KIND = "kind"
            const val SOURCE_SESSION = "sourceSession"
            const val TARGET_SESSION = "targetSession"
        }

        fun of(signal: WebRtcSignal): SignalHeader = SignalHeader(signal.kind, signal.sourceSession, signal.targetSession)

        fun decode(bytes: ByteArray): SignalHeader {
            val reader = ByteReader(bytes)
            val header = SignalHeader(
                kind = WebRtcSignalKind.fromWireValue(reader.readByte()),
                sourceSession = WebRtcSessionId(reader.readUuid()),
                targetSession = reader.readNullableUuid()?.let(::WebRtcSessionId),
            )
            WireExtensions.readTrailing(reader)
            reader.requireFullyRead()
            return header
        }
    }
}
