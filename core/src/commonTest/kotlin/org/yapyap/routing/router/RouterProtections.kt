package org.yapyap.routing.router

import kotlinx.coroutines.flow.MutableSharedFlow
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.store.BootstrapKeySource
import org.yapyap.protection.envelope.BootstrapProtection
import org.yapyap.protection.envelope.FileProtection
import org.yapyap.protection.envelope.HopProtection
import org.yapyap.protection.envelope.MessageProtection
import org.yapyap.protection.envelope.WebRtcSignalProtection
import org.yapyap.protection.service.EnvelopeProtections
import org.yapyap.protocol.ContentId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.SealKey
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.FileRequest
import org.yapyap.protocol.envelopes.FileSeal
import org.yapyap.protocol.envelopes.MessagePayload
import org.yapyap.protocol.envelopes.SignalHeader
import org.yapyap.protocol.envelopes.UnsignedEnvelope
import org.yapyap.protocol.envelopes.WebRtcSignal

/** Hop layer that signs with a zeroed signature and verifies everything. */
internal class FakeHopProtection(
    private val crypto: CryptoProvider = DefaultCryptoProvider(),
) : HopProtection {
    override suspend fun sign(envelope: UnsignedEnvelope): BinaryEnvelope =
        envelope.signed(ByteArray(BinaryEnvelope.SIGNATURE_BYTES))

    override suspend fun verify(envelope: BinaryEnvelope): Boolean = true

    override suspend fun contentId(content: ByteArray): ContentId = ContentId(crypto.sha256(content))
}

/** Plaintext message content: encode/decode with the real codec, no crypto. */
internal class FakeMessageProtection : MessageProtection {
    override val sessionRestarts = MutableSharedFlow<PeerId>(extraBufferCapacity = 8)

    override suspend fun seal(payload: MessagePayload, finalTarget: PeerId): ByteArray = payload.encode()

    override suspend fun open(content: ByteArray, origin: PeerId): MessagePayload = MessagePayload.decode(content)
}

/** Plaintext signal content: the payload rides in the clear. */
internal class FakeWebRtcSignalProtection : WebRtcSignalProtection {
    override suspend fun seal(signal: WebRtcSignal): ByteArray = signal.payload

    override suspend fun open(
        content: ByteArray,
        header: SignalHeader,
        source: PeerId,
        target: PeerId,
    ): WebRtcSignal = header.signal(source, target, payload = content)
}

/**
 * No real crypto — seals/REQUESTs ride as their encodings, chunk "ciphertext" is the
 * plaintext plus [FileProtection.CHUNK_OVERHEAD_BYTES] of padding so every size a relay
 * or receiver checks matches the real protection's.
 */
internal class FakeFileProtection : FileProtection {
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

internal fun passthroughProtections(
    crypto: CryptoProvider = DefaultCryptoProvider(),
    file: FileProtection = FakeFileProtection(),
    keySource: BootstrapKeySource = BootstrapKeySource { null },
): EnvelopeProtections = EnvelopeProtections(
    hop = FakeHopProtection(crypto),
    signal = FakeWebRtcSignalProtection(),
    message = FakeMessageProtection(),
    bootstrap = BootstrapProtection(crypto, keySource),
    file = file,
)

internal fun PassthroughFakeEnvelopeProtectionService(
    crypto: CryptoProvider = DefaultCryptoProvider(),
    fileProtection: FileProtection = FakeFileProtection(),
): EnvelopeProtections = passthroughProtections(crypto, fileProtection)
