package org.yapyap.protocol.envelopes

import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.RoomId

/** Decodes [bytes] and requires the node to be a [T]. */
internal inline fun <reified T : DagPayload> decodeNode(bytes: ByteArray): T {
    val node = DagPayload.decode(bytes)
    check(node is T) { "expected ${T::class.simpleName} but decoded ${node::class.simpleName}" }
    return node
}

/** The header after family and format version: `type | messageId | roomId | sender | device | prevIds | createdAt`, written independently of the codec. */
private fun DagPayload.headerBytes(inRoom: RoomId = roomId): ByteArray {
    val header = ByteWriter(128)
    header.writeByte(payloadType.wireValue.toInt())
    header.writeMessageId(messageId)
    header.writeUuid(inRoom.value)
    header.writeString(senderAccountId.id)
    header.writePeerId(authorDeviceId)
    header.writeInt(prevIds.size)
    prevIds.forEach { header.writeMessageId(it) }
    header.writeLong(createdAt.epochSeconds)
    return header.toByteArray()
}

/** The node's body bytes (body version 1), sliced out of its encoding. */
internal fun DagPayload.bodyBytes(): ByteArray {
    val unsigned = encodeForAuthorSigning()
    return unsigned.copyOfRange(2 + headerBytes().size + BODY_VERSION_AND_LENGTH_BYTES, unsigned.size)
}

/**
 * The node's header around an arbitrary [bodyVersion] and [body], as a newer writer would produce it.
 * [bodyLength] defaults to the body's size; pass another value to build a lying length,
 * [formatVersion] another layout version and [inRoom] another room than the node's own.
 */
internal fun DagPayload.encodeNode(
    bodyVersion: Int,
    body: ByteArray,
    bodyLength: Int = body.size,
    formatVersion: Int = DagPayload.FORMAT_VERSION,
    withSignature: Boolean = true,
    inRoom: RoomId = roomId,
): ByteArray {
    val out = ByteWriter(256 + body.size)
    out.writeByte(family.wireValue.toInt())
    out.writeByte(formatVersion)
    out.writeBytes(headerBytes(inRoom))
    out.writeByte(bodyVersion)
    out.writeInt(bodyLength)
    out.writeBytes(body)
    if (withSignature) out.writeNullableByteArray(authorSignature)
    return out.toByteArray()
}

private const val BODY_VERSION_AND_LENGTH_BYTES = 1 + 4
