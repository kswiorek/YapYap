package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.MAX_CALL_WATCHING
import org.yapyap.protocol.MAX_DECLINED_CALLS
import org.yapyap.protocol.MAX_PING_ROOMS
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.ShownStatus
import kotlin.math.roundToInt
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * The SYSTEM family's routing header — the whole packet: SYSTEM traffic is hop-to-hop control
 * (dispositions, pings, typing, log-off, call presence, push wakes, own-device state), never relayed and never end-to-end
 * encrypted, so it has no content. The hop signature authenticates it.
 */
internal sealed interface SystemPayload {
    val kind: SystemEnvelopeKind

    fun encode(): ByteArray

    data class PacketAck(
        val packetId: Uuid,
        val packetType: PacketType,
    ) : SystemPayload {
        override val kind: SystemEnvelopeKind = SystemEnvelopeKind.PACKET_ACK

        override fun encode(): ByteArray {
            val writer = ByteWriter(1 + Uuid.SIZE_BYTES + 1)
            writer.writeByte(kind.wireValue)
            writer.writeUuid(packetId)
            writer.writeByte(packetType.wireValue)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): PacketAck {
                val reader = ByteReader(bytes)
                require(SystemEnvelopeKind.fromWireValue(reader.readByte()) == SystemEnvelopeKind.PACKET_ACK) {
                    "Expected PACKET_ACK payload kind"
                }
                val packetId = reader.readUuid()
                val packetType = PacketType.fromWireValue(reader.readByte())
                reader.requireFullyRead()
                return PacketAck(
                    packetId = packetId,
                    packetType = packetType,
                )
            }
        }
    }

    data class PacketNack(
        val packetId: Uuid,
        val packetType: PacketType,
        /**
         * Null when the reason byte came from a newer peer and is unrecognized here.
         * Encoding requires a non-null reason — we only ever send reasons we produced.
         */
        val reason: PacketNackReason?,
        val reasonText: String?,
    ) : SystemPayload {
        override val kind: SystemEnvelopeKind = SystemEnvelopeKind.PACKET_NACK

        override fun encode(): ByteArray {
            val reasonValue = requireNotNull(reason) { "PacketNack with an unrecognized reason cannot be encoded" }
            val writer = ByteWriter(21 + (reasonText?.length ?: 0))
            writer.writeByte(kind.wireValue)
            writer.writeUuid(packetId)
            writer.writeByte(packetType.wireValue)
            writer.writeByte(reasonValue.wireValue)
            writer.writeNullableString(reasonText)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): PacketNack {
                val reader = ByteReader(bytes)
                require(SystemEnvelopeKind.fromWireValue(reader.readByte()) == SystemEnvelopeKind.PACKET_NACK) {
                    "Expected PACKET_NACK payload kind"
                }
                val packetId = reader.readUuid()
                val packetType = PacketType.fromWireValue(reader.readByte())
                val reason = PacketNackReason.fromWireValue(reader.readByte())
                val reasonText = reader.readNullableString()
                reader.requireFullyRead()
                return PacketNack(
                    packetId = packetId,
                    packetType = packetType,
                    reason = reason,
                    reasonText = reasonText,
                )
            }
        }
    }

    /**
     * Fire-and-forget presence signal sent periodically over an open WebRTC session while the
     * author is composing a message. The presence of the indicator means "typing"; there is no
     * explicit stop message. [intervalMillis] is the sender's send cadence — a receiver that sees
     * no further indicator within roughly 2x this interval considers the author idle.
     */
    data class TypingIndicator(
        val roomId: RoomId,
        val intervalMillis: Int,
    ) : SystemPayload {
        override val kind: SystemEnvelopeKind = SystemEnvelopeKind.TYPING_INDICATOR

        override fun encode(): ByteArray {
            val writer = ByteWriter(1 + Uuid.SIZE_BYTES + 4)
            writer.writeByte(kind.wireValue)
            writer.writeUuid(roomId.value)
            writer.writeInt(intervalMillis)
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): TypingIndicator {
                val reader = ByteReader(bytes)
                require(SystemEnvelopeKind.fromWireValue(reader.readByte()) == SystemEnvelopeKind.TYPING_INDICATOR) {
                    "Expected TYPING_INDICATOR payload kind"
                }
                val roomId = RoomId(reader.readUuid())
                val intervalMillis = reader.readInt()
                reader.requireFullyRead()
                return TypingIndicator(
                    roomId = roomId,
                    intervalMillis = intervalMillis,
                )
            }
        }
    }

    /**
     * One device's place in a call (docs/modules/av/design.md §4.1). [sentAt] is the sender's clock when it sent
     * this: presence takes Tor or WebRTC, so one can overtake an older one, and the receiver keeps the newest by
     * comparing it with the same device's earlier ones only (no skew between devices).
     */
    data class CallPresence(
        val roomId: RoomId,
        val state: CallPresenceState,
        val joinedAgoMillis: Long,
        val flags: CallFlags,
        val watching: List<CallWatch>,
        val intervalMillis: Int,
        val sentAt: Instant,
        /** The most the sender of this takes of each video sent to it; null when it did not say (see [readsLimits]). */
        val receiving: VideoLimit?,
        /**
         * Whether the sender of this can read [receiving]. Versions up to v0.4.2-beta3 refuse a packet that has it, so it
         * goes only to devices that said this (kswiorek/YapYap#75 removes both once everybody has updated).
         */
        val readsLimits: Boolean = true,
    ) : SystemPayload {
        init {
            require(joinedAgoMillis >= 0) { "joinedAgoMillis must be >= 0" }
            require(intervalMillis > 0) { "intervalMillis must be > 0" }
            require(watching.size <= MAX_CALL_WATCHING) { "watching exceeds $MAX_CALL_WATCHING" }
            require(watching.map { it.account }.toSet().size == watching.size) { "duplicate watching account" }
        }

        override val kind: SystemEnvelopeKind = SystemEnvelopeKind.CALL_PRESENCE

        override fun encode(): ByteArray {
            val writer = ByteWriter(1 + Uuid.SIZE_BYTES + 1 + 8 + 1 + 4 + watching.sumOf { 2 + it.account.id.length + 1 } + 4 + 8 + 4 * 5)
            writer.writeByte(kind.wireValue)
            writer.writeUuid(roomId.value)
            writer.writeByte(state.wireValue)
            writer.writeLong(joinedAgoMillis)
            writer.writeByte(if (readsLimits) (flags.toWire().toInt() or READS_LIMITS).toByte() else flags.toWire())
            writer.writeInt(watching.size)
            watching.forEach {
                writer.writeString(it.account.id)
                writer.writeByte(it.toWire())
            }
            writer.writeInt(intervalMillis)
            writer.writeLong(sentAt.toEpochMilliseconds())
            receiving?.writeTo(writer)
            return writer.toByteArray()
        }

        companion object {
            /** The bit of the flags byte that says [readsLimits]; older versions ignore it. */
            private const val READS_LIMITS = 0x10

            fun decode(bytes: ByteArray): CallPresence {
                val reader = ByteReader(bytes)
                require(SystemEnvelopeKind.fromWireValue(reader.readByte()) == SystemEnvelopeKind.CALL_PRESENCE) {
                    "Expected CALL_PRESENCE payload kind"
                }
                val roomId = RoomId(reader.readUuid())
                val state = CallPresenceState.fromWireValue(reader.readByte())
                val joinedAgoMillis = reader.readLong()
                val flagsByte = reader.readByte()
                val count = reader.readCount(MAX_CALL_WATCHING, 4)
                val watching = List(
                    count,
                    init = {
                        val account = AccountId(reader.readString())
                        val sources = reader.readByte()
                        CallWatch.fromWire(account, sources)
                    },
                )
                val intervalMillis = reader.readInt()
                val sentAt = Instant.fromEpochMilliseconds(reader.readLong())
                val receiving = if (reader.remaining > 0) VideoLimit.readFrom(reader) else null
                reader.requireFullyRead()
                return CallPresence(
                    roomId = roomId,
                    state = state,
                    joinedAgoMillis = joinedAgoMillis,
                    flags = CallFlags.fromWire(flagsByte),
                    watching = watching,
                    intervalMillis = intervalMillis,
                    sentAt = sentAt,
                    receiving = receiving,
                    readsLimits = flagsByte.toInt() and READS_LIMITS != 0,
                )
            }
        }
    }

    data class Ping(
        val pingId: Uuid,
        /**
         * Distinguishes an original probe from an echo/response.
         * - `false` (probe): the sender is probing us and expects a reply echoing [pingId].
         * - `true` (reply): an answer to a probe we sent earlier; it must never be re-echoed.
         *
         * Making this explicit (rather than inferring "reply" from whether [pingId] is in our own
         * pending set) means a delayed/lost reply can never be mistaken for a fresh probe and cause
         * an endless ping-pong between two nodes.
         */
        val isReply: Boolean = false,
        /**
         * The sender's self-measured reachability score in `[0, 1]` (what fraction of wall-clock
         * time it is up and able to send pings). Encoded on the wire as a single byte (0..255) to
         * keep the envelope compact. The receiver blends this with its own measured score.
         */
        val selfReportedAvailability: Double = 0.5,
        /**
         * The sender's chainable frontier per room: tips with transitively complete
         * local ancestry. A tip unknown to the receiver means the receiver is behind
         * on that branch.
         */
        val roomFrontiers: List<Pair<RoomId, List<MessageId>>>,
    ) : SystemPayload {
        override val kind: SystemEnvelopeKind = SystemEnvelopeKind.PING
        override fun encode(): ByteArray {
            val writer =
                ByteWriter(16 + Uuid.SIZE_BYTES + 2 + roomFrontiers.sumOf { Uuid.SIZE_BYTES + 4 + it.second.size * Uuid.SIZE_BYTES })
            writer.writeByte(kind.wireValue)
            writer.writeUuid(pingId)
            writer.writeByte(if (isReply) 1 else 0)
            writer.writeByte(selfReportedAvailability.coerceIn(0.0, 1.0).times(255.0).roundToInt().coerceIn(0, 255))
            writer.writeInt(roomFrontiers.size)
            roomFrontiers
                .forEach { (roomId, tips) ->
                    writer.writeUuid(roomId.value)
                    writer.writeInt(tips.size)
                    tips.forEach { writer.writeMessageId(it) }
                }
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): Ping {
                val reader = ByteReader(bytes)
                require(SystemEnvelopeKind.fromWireValue(reader.readByte()) == SystemEnvelopeKind.PING) {
                    "Expected PING payload kind"
                }
                val pingId = reader.readUuid()
                val isReply = reader.readByte().toInt() == 1
                val selfReportedAvailability = (reader.readByte().toInt() and 0xFF) / 255.0
                val count = reader.readCount(MAX_PING_ROOMS, Uuid.SIZE_BYTES + 4)
                val roomFrontiers = List(
                    count,
                    init = {
                        val roomId = RoomId(reader.readUuid())
                        val tips = reader.readMessageIdList(MAX_WIRE_ID_LIST)
                        roomId to tips
                    },
                )
                reader.requireFullyRead()
                return Ping(pingId, isReply, selfReportedAvailability, roomFrontiers)
            }
        }
    }

    /**
     * Asks a push provider to wake [targetDeviceId] (docs/modules/mobile/push-notifications.md §1). It names the device, never
     * a token, which the provider looks up on the chain, and doesn't say what for. The ACK means the push service
     * accepted the push; `DECLINED` and `UNAVAILABLE` send the asker on to another provider.
     *
     * [sealedPayload] is future-proofing, kept on purpose: always null and read by nobody today. It is reserved for
     * an end-to-end encrypted envelope carried inside the push, opaque to the gateway (Stage 2, undecided).
     */
    data class PushWake(
        val targetDeviceId: PeerId,
        val sealedPayload: ByteArray? = null,
    ) : SystemPayload {
        override val kind: SystemEnvelopeKind = SystemEnvelopeKind.PUSH_WAKE

        init {
            if (sealedPayload != null) {
                require(sealedPayload.size in 1..MAX_PUSH_SEALED_PAYLOAD_BYTES) {
                    "sealedPayload of ${sealedPayload.size} bytes is outside 1..$MAX_PUSH_SEALED_PAYLOAD_BYTES"
                }
            }
        }

        override fun encode(): ByteArray {
            val writer = ByteWriter(1 + 66 + 1 + 4 + (sealedPayload?.size ?: 0))
            writer.writeByte(kind.wireValue)
            writer.writePeerId(targetDeviceId)
            writer.writeNullableByteArray(sealedPayload)
            return writer.toByteArray()
        }

        override fun equals(other: Any?): Boolean =
            other is PushWake &&
                    targetDeviceId == other.targetDeviceId &&
                    sealedPayload.contentEquals(other.sealedPayload)

        override fun hashCode(): Int {
            var result = targetDeviceId.hashCode()
            result = 31 * result + (sealedPayload?.contentHashCode() ?: 0)
            return result
        }

        companion object {
            fun decode(bytes: ByteArray): PushWake {
                val reader = ByteReader(bytes)
                require(SystemEnvelopeKind.fromWireValue(reader.readByte()) == SystemEnvelopeKind.PUSH_WAKE) {
                    "Expected PUSH_WAKE payload kind"
                }
                val targetDeviceId = reader.readPeerId()
                val sealedPayload = reader.readNullableByteArray(MAX_PUSH_SEALED_PAYLOAD_BYTES)
                reader.requireFullyRead()
                return PushWake(targetDeviceId, sealedPayload)
            }
        }
    }

    /**
     * What a device tells the account's other devices of itself (docs/modules/mobile/push-notifications.md §5.2), and nobody
     * else: whether its user is [active] there and it takes care of their alerts, and the rooms whose call, still
     * young enough to ring, its user declined or left. It is the whole state, so each one replaces the last.
     */
    data class OwnDeviceState(
        val active: Boolean,
        val declinedCalls: Set<RoomId>,
    ) : SystemPayload {
        init {
            require(declinedCalls.size <= MAX_DECLINED_CALLS) { "declinedCalls exceeds $MAX_DECLINED_CALLS" }
        }

        override val kind: SystemEnvelopeKind = SystemEnvelopeKind.OWN_DEVICE_STATE

        override fun encode(): ByteArray {
            val writer = ByteWriter(1 + 1 + 4 + declinedCalls.size * Uuid.SIZE_BYTES)
            writer.writeByte(kind.wireValue)
            writer.writeByte(if (active) 1 else 0)
            writer.writeInt(declinedCalls.size)
            declinedCalls.forEach { writer.writeUuid(it.value) }
            return writer.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): OwnDeviceState {
                val reader = ByteReader(bytes)
                require(SystemEnvelopeKind.fromWireValue(reader.readByte()) == SystemEnvelopeKind.OWN_DEVICE_STATE) {
                    "Expected OWN_DEVICE_STATE payload kind"
                }
                val active = reader.readFlag()
                val declined = List(reader.readCount(MAX_DECLINED_CALLS, Uuid.SIZE_BYTES)) { RoomId(reader.readUuid()) }
                reader.requireFullyRead()
                return OwnDeviceState(active, declined.toSet())
            }
        }
    }

    object LogOff : SystemPayload {
        override val kind: SystemEnvelopeKind = SystemEnvelopeKind.LOG_OFF
        override fun encode(): ByteArray {
            val writer = ByteWriter(1)
            writer.writeByte(kind.wireValue)
            return writer.toByteArray()
        }

        fun decode(bytes: ByteArray): LogOff {
            val reader = ByteReader(bytes)
            require(SystemEnvelopeKind.fromWireValue(reader.readByte()) == SystemEnvelopeKind.LOG_OFF) {
                "Expected LOG_OFF payload kind"
            }
            reader.requireFullyRead()
            return this
        }
    }

    /**
     * What a device tells the devices of other accounts of its user (docs/modules/shown-status.md §4): the [status]
     * they show. Each one replaces the last.
     */
    data class ShownStatusState(val status: ShownStatus) : SystemPayload {
        override val kind: SystemEnvelopeKind = SystemEnvelopeKind.SHOWN_STATUS

        override fun encode(): ByteArray = byteArrayOf(kind.wireValue, status.wireValue)

        companion object {
            fun decode(bytes: ByteArray): ShownStatusState {
                val reader = ByteReader(bytes)
                require(SystemEnvelopeKind.fromWireValue(reader.readByte()) == SystemEnvelopeKind.SHOWN_STATUS) {
                    "Expected SHOWN_STATUS payload kind"
                }
                val wire = reader.readByte()
                val status = requireNotNull(ShownStatus.fromWireValue(wire)) { "Unknown shown status: $wire" }
                reader.requireFullyRead()
                return ShownStatusState(status)
            }
        }
    }

    companion object {
        fun decode(bytes: ByteArray): SystemPayload {
            val kind = SystemEnvelopeKind.fromWireValue(ByteReader(bytes).readByte())
            return when (kind) {
                SystemEnvelopeKind.PACKET_ACK -> PacketAck.decode(bytes)
                SystemEnvelopeKind.PACKET_NACK -> PacketNack.decode(bytes)
                SystemEnvelopeKind.TYPING_INDICATOR -> TypingIndicator.decode(bytes)
                SystemEnvelopeKind.PING -> Ping.decode(bytes)
                SystemEnvelopeKind.LOG_OFF -> LogOff.decode(bytes)
                SystemEnvelopeKind.CALL_PRESENCE -> CallPresence.decode(bytes)
                SystemEnvelopeKind.PUSH_WAKE -> PushWake.decode(bytes)
                SystemEnvelopeKind.OWN_DEVICE_STATE -> OwnDeviceState.decode(bytes)
                SystemEnvelopeKind.SHOWN_STATUS -> ShownStatusState.decode(bytes)
            }
        }
    }
}

internal enum class SystemEnvelopeKind(val wireValue: Byte) {
    PACKET_ACK(1),
    PACKET_NACK(2),

    // 3 and 4 were the old SYNC_REQUEST/SYNC_NACK kinds, retired: sync requests now travel as
    // sealed MESSAGE-family content (SyncPayload.Request). Do not reuse these values.
    TYPING_INDICATOR(5),
    PING(6),
    LOG_OFF(7),
    CALL_PRESENCE(8),
    PUSH_WAKE(9),
    OWN_DEVICE_STATE(10),
    SHOWN_STATUS(11);

    companion object {
        fun fromWireValue(value: Byte): SystemEnvelopeKind =
            entries.firstOrNull { it.wireValue == value }
                ?: error("Unsupported system envelope kind wire value: $value")
    }
}

/**
 * Terminal or healable verdicts for a rejected packet. Each value's KDoc states the
 * sender-side outbox action; [org.yapyap.routing.policy.nackActionFor] is the single
 * enforcement point.
 *
 * DEFER dispositions never appear here — they are silent by design (see
 * [org.yapyap.routing.inbound.inboundResultForProtectionFailure]) and rely on the
 * sender's own resend cadence.
 */
public enum class PacketNackReason(public val wireValue: Byte) {
    // --- Sender action: REMOVE the outbox row. The verdict is final for these bytes. ---

    /**
     * The receiver's protection layer rejected the packet permanently (bad signature,
     * replay, session violation, decryption-auth failure). Sender: remove.
     */
    PERMANENT_PROTECTION_FAILED(1),

    /** Payload structurally undecodable for the claimed type. Sender: remove. */
    DECODE_FAILED(2),

    /**
     * Packet type unknown to this receiver (version skew). Sender: remove — the peer
     * pulls the message via sync after updating.
     */
    UNSUPPORTED_TYPE(3),

    /** Envelope expired before processing. Sender: remove. */
    EXPIRED(4),

    /**
     * The receiver understood the packet but refuses it on policy grounds (e.g. a recovery
     * responder that is itself mid-onboarding, or a request for a non-ACTIVE account).
     * Sender: remove — same target will not change its mind.
     */
    DECLINED(5),

    /**
     * The receiver would do what the packet asks, but what it needs for that fails right now (a push service that
     * doesn't answer). Sender: remove, and ask another device; this one may be asked again later.
     */
    UNAVAILABLE(7),

    // --- Sender action: KEEP the outbox row. The context may heal; the fast-attempt
    //     budget self-limits the resend cadence. ---

    /**
     * Envelope reached a device other than its target (stale endpoint mapping, relay
     * misdelivery). Endpoint reconciliation self-heals the mapping. Sender: keep.
     */
    WRONG_TARGET(6);

    internal companion object {
        /**
         * Null = reason byte from a newer peer. The sender must never act destructively
         * on confusion — see [org.yapyap.routing.policy.nackActionFor].
         */
        fun fromWireValue(value: Byte): PacketNackReason? =
            entries.firstOrNull { it.wireValue == value }
    }
}
