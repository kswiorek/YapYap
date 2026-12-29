package org.yapyap.orchestrator.dag

import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.signature.SignatureProvider
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.persistence.ChatWorld
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.FakeLocalConfirmation
import org.yapyap.testfixtures.FakeSignatureProvider
import org.yapyap.testfixtures.NoDerivedRooms
import org.yapyap.testfixtures.epochSeconds
import kotlin.uuid.Uuid

/**
 * A [DefaultDagEngine] over the app's real message, causal hold and room stores, seen from [localAccount]'s device,
 * with builders for nodes as they arrive from others (by [remoteAccount]'s device unless told otherwise).
 */
internal class DagHarness(
    val localAccount: AccountId = AccountId("dag-sender-account"),
    val localDevice: PeerId = PeerId("test-device-id"),
    val remoteAccount: AccountId = AccountId("dag-remote-account"),
    val remoteDevice: PeerId = PeerId("remote-device-id"),
    private val identityReader: IdentityReader = FakeLocalConfirmation(),
    /** Whether the engine knows the accounts' direct rooms. */
    private val derivedRooms: Boolean = false,
) : AutoCloseable {
    private val world = ChatWorld()
    /** A text channel that already has its row, as a room this device knows. */
    val room get() = world.room
    val messages = world.messages
    val causalHolds = world.causalHolds
    val rooms = world.rooms
    val crypto = DefaultCryptoProvider()
    val clock = FakeClock(epochSeconds(1_000_000L))
    private val identities = FakeIdentities(localDeviceId = localDevice, localAccountId = localAccount)

    val engine = engine()

    /** Another engine over the same stores, judging signatures by [signatures]. */
    fun engine(signatures: SignatureProvider = FakeSignatureProvider()) = DefaultDagEngine(
        messageRepository = messages,
        causalHoldRepository = causalHolds,
        roomRepository = rooms,
        derivedRooms = if (derivedRooms) DefaultDerivedRooms(identityReader, identities, crypto) else NoDerivedRooms,
        identityReader = identityReader,
        localIdentity = identities,
        signatureProvider = signatures,
        cryptoProvider = crypto,
        clock = clock,
    )

    override fun close() = world.close()

    suspend fun stored(id: MessageId): StoredMessage? = messages.findById(id)

    /** How many nodes are stored, in every room. */
    fun storedCount(): Int = world.number("SELECT count(*) FROM messages").toInt()

    /** The state [payload] ends up in: the ingest's verdict, or the stored row's when it was a duplicate. */
    suspend fun stateOf(payload: DagPayload): VerificationState? =
        engine.ingest(payload)?.verificationState ?: stored(payload.messageId)?.verificationState

    fun text(
        roomId: RoomId,
        prevIds: List<MessageId>,
        body: String = "hi",
        author: AccountId = remoteAccount,
        device: PeerId = remoteDevice,
        id: MessageId = MessageId(Uuid.random()),
    ) = DagPayload.Text(
        messageId = id,
        roomId = roomId,
        senderAccountId = author,
        authorDeviceId = device,
        authorSignature = SIGNATURE,
        prevIds = prevIds,
        createdAt = clock.now(),
        text = body,
    )

    fun roomEvent(
        roomId: RoomId,
        prevIds: List<MessageId>,
        eventBytes: ByteArray,
        author: AccountId = remoteAccount,
        device: PeerId = remoteDevice,
    ) = DagPayload.RoomEvent(
        messageId = MessageId(Uuid.random()),
        roomId = roomId,
        senderAccountId = author,
        authorDeviceId = device,
        prevIds = prevIds,
        createdAt = clock.now(),
        eventBytes = eventBytes,
        authorSignature = SIGNATURE,
    )

    companion object {
        /** What [FakeSignatureProvider] signs with. */
        val SIGNATURE = byteArrayOf(0x01, 0x02, 0x03)
    }
}
