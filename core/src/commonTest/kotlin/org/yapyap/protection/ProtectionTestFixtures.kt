package org.yapyap.protection

import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.crypto.e2ee.CryptoPeerLocks
import org.yapyap.crypto.e2ee.CryptoSessionConfig
import org.yapyap.crypto.e2ee.MapBackedCryptoSessionStore
import org.yapyap.crypto.e2ee.TestPeerIdentity
import org.yapyap.crypto.e2ee.buildTestPeerIdentity
import org.yapyap.crypto.e2ee.testCryptoLimits
import org.yapyap.crypto.e2ee.manager.DefaultCryptoSessionManager
import org.yapyap.crypto.e2ee.session.X3dhHandshake
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.InMemoryOneTimePreKeyStore
import org.yapyap.testfixtures.InMemoryPeerOneTimePreKeyStore
import org.yapyap.crypto.e2ee.CryptoPeers
import org.yapyap.crypto.keys.EncryptionKeyPair
import org.yapyap.crypto.keys.SigningKeyPair
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.protection.envelope.FileProtection
import org.yapyap.protection.envelope.MessageProtection
import org.yapyap.protection.envelope.RatchetFileProtection
import org.yapyap.protection.envelope.RatchetMessageProtection
import org.yapyap.protection.envelope.RatchetSealer
import org.yapyap.protection.envelope.RatchetWebRtcSignalProtection
import org.yapyap.protection.envelope.WebRtcSignalProtection
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ContentId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SealKey
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.FileManifest
import org.yapyap.protocol.envelopes.FileRequest
import org.yapyap.protocol.envelopes.FileSeal
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.SignalHeader
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.protocol.envelopes.WebRtcSessionId
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.protocol.envelopes.WebRtcSignalKind
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.testfixtures.epochSeconds
import kotlin.uuid.Uuid

internal object FixturePeerIds {
    val A = PeerId("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    val B = PeerId("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
}

internal fun sampleTextPayload(): DagPayload.Text =
    DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = RoomId(Uuid.random()),
        senderAccountId = AccountId("acct-1"),
        prevIds = emptyList(),
        createdAt = epochSeconds(0L),
        text = "hello",
        authorDeviceId = PeerId("test-device"),
        authorSignature = byteArrayOf(0x01, 0x02, 0x03),
    )

internal fun sampleWebRtcSignal(source: PeerId, target: PeerId): WebRtcSignal =
    WebRtcSignal(
        kind = WebRtcSignalKind.OFFER,
        source = source,
        target = target,
        sourceSession = WebRtcSessionId.next(),
        targetSession = WebRtcSessionId.next(),
        payload = byteArrayOf(0x01, 0x02, 0x03),
    )

internal fun samplePacketAckPayload(
    packetId: Uuid = Uuid.random(),
    packetType: PacketType = PacketType.MESSAGE,
): SystemPayload.PacketAck =
    SystemPayload.PacketAck(
        packetId = packetId,
        packetType = packetType,
    )

internal fun samplePacketNackPayload(
    packetId: Uuid = Uuid.random(),
    packetType: PacketType = PacketType.MESSAGE,
    reason: PacketNackReason = PacketNackReason.PERMANENT_PROTECTION_FAILED,
    reasonText: String? = "bad sig",
): SystemPayload.PacketNack =
    SystemPayload.PacketNack(
        packetId = packetId,
        packetType = packetType,
        reason = reason,
        reasonText = reasonText,
    )

internal fun sampleFileSeal(key: SealKey): FileSeal =
    FileSeal(
        manifest = FileManifest(
            FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
            1000L,
            1024 * 1024,
            listOf(ByteArray(32) { 1 }),
            "photo.jpg",
            "image/jpeg"
        ),
        key = key,
    )

/**
 * Local signing key plus two distinct [PeerId]s for source/target roles.
 */
internal suspend fun samplePeerTriplet(crypto: DefaultCryptoProvider): Triple<SigningKeyPair, PeerId, PeerId> {
    val localSigning = crypto.generateSigningKeyPair()
    val sourcePeer = crypto.peerIdFromPublicKey(localSigning.publicKey)
    val remoteSigning = crypto.generateSigningKeyPair()
    val targetPeer = crypto.peerIdFromPublicKey(remoteSigning.publicKey)
    return Triple(localSigning, sourcePeer, targetPeer)
}

internal suspend fun deviceRecordFor(
    crypto: DefaultCryptoProvider,
    signingKeys: SigningKeyPair,
    encryptionKeys: EncryptionKeyPair,
): DeviceIdentity {
    val peerId = crypto.peerIdFromPublicKey(signingKeys.publicKey)
    return DeviceIdentity(
        deviceId = peerId,
        signingKey = signingKeys.publicKey,
        encryptionKey = encryptionKeys.publicKey,
    )
}

/** One ratchet sealer per direction over real crypto sessions between two fresh test peers. */
internal data class RatchetPair(
    val sender: RatchetSealer,
    val receiver: RatchetSealer,
    val sourcePeer: PeerId,
    val targetPeer: PeerId,
)

internal suspend fun sampleRatchetPair(peers: CryptoPeers): RatchetPair {
    val (sender, receiver) = peers.pair()
    return RatchetPair(
        sender = RatchetSealer(sender.manager),
        receiver = RatchetSealer(receiver.manager),
        sourcePeer = sender.id,
        targetPeer = receiver.id,
    )
}

internal data class MessageProtectionPair(
    val sender: MessageProtection,
    val receiver: MessageProtection,
    val sourcePeer: PeerId,
    val targetPeer: PeerId,
)

internal suspend fun sampleMessageProtectionPair(peers: CryptoPeers): MessageProtectionPair {
    val ratchets = sampleRatchetPair(peers)
    return MessageProtectionPair(
        sender = RatchetMessageProtection(ratchets.sender),
        receiver = RatchetMessageProtection(ratchets.receiver),
        sourcePeer = ratchets.sourcePeer,
        targetPeer = ratchets.targetPeer,
    )
}

/**
 * For tests outside this area, over in-memory stores: unlike [CryptoPeers] they take a frame from a device they have no
 * record of.
 */
internal suspend fun sampleMessageProtectionPair(crypto: DefaultCryptoProvider): MessageProtectionPair {
    val sender = buildTestPeerIdentity(crypto, "rp-sender")
    val receiver = buildTestPeerIdentity(crypto, "rp-receiver")
    return MessageProtectionPair(
        sender = RatchetMessageProtection(RatchetSealer(memoryManager(crypto, sender, receiver))),
        receiver = RatchetMessageProtection(RatchetSealer(memoryManager(crypto, receiver, sender))),
        sourcePeer = sender.device.deviceId,
        targetPeer = receiver.device.deviceId,
    )
}

private fun memoryManager(
    crypto: DefaultCryptoProvider,
    local: TestPeerIdentity,
    peer: TestPeerIdentity,
): DefaultCryptoSessionManager {
    val identities = FakeIdentities(local.device.deviceId, local = local, peers = listOf(peer), crypto = crypto)
    val oneTimePreKeys = InMemoryOneTimePreKeyStore(crypto)
    return DefaultCryptoSessionManager(
        crypto = crypto,
        x3dh = X3dhHandshake(crypto),
        sessionStore = MapBackedCryptoSessionStore(oneTimePreKeys),
        localIdentity = identities,
        localKeys = identities,
        peerKeys = identities,
        oneTimePreKeys = oneTimePreKeys,
        peerOneTimePreKeys = InMemoryPeerOneTimePreKeyStore(),
        clock = FakeClock(epochSeconds(0)),
        sessionConfig = MutableStateFlow(CryptoSessionConfig()),
        cryptoLimits = testCryptoLimits(),
        peerLocks = CryptoPeerLocks(),
    )
}

internal data class SignalProtectionPair(
    val sender: WebRtcSignalProtection,
    val receiver: WebRtcSignalProtection,
    val sourcePeer: PeerId,
    val targetPeer: PeerId,
)

internal suspend fun sampleSignalProtectionPair(peers: CryptoPeers): SignalProtectionPair {
    val ratchets = sampleRatchetPair(peers)
    return SignalProtectionPair(
        sender = RatchetWebRtcSignalProtection(ratchets.sender),
        receiver = RatchetWebRtcSignalProtection(ratchets.receiver),
        sourcePeer = ratchets.sourcePeer,
        targetPeer = ratchets.targetPeer,
    )
}

internal data class FileProtectionPair(
    val sender: FileProtection,
    val receiver: FileProtection,
    val sourcePeer: PeerId,
    val targetPeer: PeerId,
)

internal suspend fun sampleFileProtectionPair(peers: CryptoPeers): FileProtectionPair {
    val ratchets = sampleRatchetPair(peers)
    return FileProtectionPair(
        sender = RatchetFileProtection(ratchets.sender, peers.crypto),
        receiver = RatchetFileProtection(ratchets.receiver, peers.crypto),
        sourcePeer = ratchets.sourcePeer,
        targetPeer = ratchets.targetPeer,
    )
}

/**
 * No crypto — content passes through in the clear, for routing-adjacent contract tests only.
 * Chunk "ciphertext" is the plaintext plus [FileProtection.CHUNK_OVERHEAD_BYTES] of padding,
 * so every size a relay or receiver checks matches the real protection's.
 */
internal class PassthroughFileProtection : FileProtection {
    override suspend fun seal(seal: FileSeal, target: PeerId): ByteArray = seal.encode()

    override suspend fun openSeal(content: ByteArray, origin: PeerId): FileSeal = FileSeal.decode(content)

    override suspend fun encryptChunk(
        sealId: ContentId,
        key: SealKey,
        offset: Long,
        plaintext: ByteArray,
    ): ByteArray = plaintext + ByteArray(FileProtection.CHUNK_OVERHEAD_BYTES)

    override suspend fun decryptChunk(
        sealId: ContentId,
        key: SealKey,
        offset: Long,
        ciphertext: ByteArray,
    ): ByteArray =
        ciphertext.copyOfRange(0, ciphertext.size - FileProtection.CHUNK_OVERHEAD_BYTES)

    override suspend fun sealRequest(request: FileRequest, target: PeerId): ByteArray = request.encode()

    override suspend fun openRequest(content: ByteArray, source: PeerId): FileRequest =
        FileRequest.decode(content)

    override fun generateSealKey(): SealKey = SealKey(ByteArray(32))
}

/** No crypto — the payload rides in the clear, for routing-adjacent contract tests only. */
internal class PassthroughMessageProtection : MessageProtection {
    override val sessionRestarts: Flow<PeerId> = emptyFlow()

    override suspend fun seal(
        payload: org.yapyap.protocol.envelopes.MessagePayload,
        finalTarget: PeerId,
    ): ByteArray = payload.encode()

    override suspend fun open(
        content: ByteArray,
        origin: PeerId,
    ): org.yapyap.protocol.envelopes.MessagePayload =
        org.yapyap.protocol.envelopes.MessagePayload.decode(content)
}

/** No crypto — the signal payload rides in the clear, for routing-adjacent contract tests only. */
internal class PassthroughSignalProtection : WebRtcSignalProtection {
    override suspend fun seal(signal: WebRtcSignal): ByteArray = signal.payload

    override suspend fun open(
        content: ByteArray,
        header: SignalHeader,
        source: PeerId,
        target: PeerId,
    ): WebRtcSignal = header.signal(source, target, payload = content)
}
