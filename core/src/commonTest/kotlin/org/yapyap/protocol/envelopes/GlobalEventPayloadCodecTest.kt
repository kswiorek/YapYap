package org.yapyap.protocol.envelopes

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.identity.SigningPublicKey
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GlobalEventPayloadCodecTest {

    private val crypto = DefaultCryptoProvider()

    private suspend fun sampleAddDevice(withSpk: Boolean): GlobalEventPayload.AddDevice {
        val signing = crypto.generateSigningKeyPair()
        val encryption = crypto.generateEncryptionKeyPair()
        val spk = crypto.generateEncryptionKeyPair()
        val deviceId = crypto.peerIdFromPublicKey(signing.publicKey)
        val accountKeys = crypto.generateSigningKeyPair()
        val accountId = crypto.accountIdFromPublicKey(accountKeys.publicKey)
        val tor = TorEndpoint("peer.onion", 443)
        val deviceType = DeviceType.DESKTOP
        val binding = accountSignedDeviceBindingBytes(
            accountId = accountId,
            deviceId = deviceId,
            signingPublicKey = signing.publicKey.bytes,
            encryptionPublicKey = encryption.publicKey.bytes,
            torEndpoint = tor,
            deviceType = deviceType,
        )
        return GlobalEventPayload.AddDevice(
            accountId = accountId,
            deviceId = deviceId,
            signingPublicKey = signing.publicKey.bytes,
            encryptionPublicKey = encryption.publicKey.bytes,
            torEndpoint = tor,
            deviceType = deviceType,
            keySignature = crypto.signDetached(accountKeys.privateKey, binding),
            signedPreKeyId = if (withSpk) "spk-test" else null,
            signedPreKeyPublicKey = if (withSpk) spk.publicKey.bytes else null,
            signedPreKeySignature = if (withSpk) {
                crypto.signDetached(signing.privateKey, spk.publicKey.bytes)
            } else {
                null
            },
        )
    }

    @Test
    fun addDevice_withSpk_encodeDecode_roundTrip() = runTest {
        val original = sampleAddDevice(withSpk = true)
        val decoded = GlobalEventPayload.AddDevice.decode(original.encode())
        assertTrue(original.encode().contentEquals(decoded.encode()))
        assertEquals(original, decoded)
    }

    @Test
    fun addDevice_withoutSpk_encodeDecode_roundTrip() = runTest {
        val original = sampleAddDevice(withSpk = false)
        val decoded = GlobalEventPayload.AddDevice.decode(original.encode())
        assertTrue(original.encode().contentEquals(decoded.encode()))
        assertEquals(original, decoded)
    }

    @Test
    fun addDevice_init_rejects_partial_spk() = runTest {
        val full = sampleAddDevice(withSpk = true)
        assertFailsWith<IllegalArgumentException> {
            full.copy(signedPreKeySignature = null)
        }
        assertFailsWith<IllegalArgumentException> {
            full.copy(signedPreKeyId = null)
        }
        assertFailsWith<IllegalArgumentException> {
            full.copy(signedPreKeyPublicKey = null)
        }
    }

    @Test
    fun addDevice_bindingBytes_ignores_spk() = runTest {
        // The account binding must cover exactly the pre-SPK fields: the SPK rides
        // alongside the authorization, it is not part of it.
        val signing = crypto.generateSigningKeyPair()
        val encryption = crypto.generateEncryptionKeyPair()
        val spk = crypto.generateEncryptionKeyPair()
        val deviceId = crypto.peerIdFromPublicKey(signing.publicKey)
        val accountKeys = crypto.generateSigningKeyPair()
        val accountId = crypto.accountIdFromPublicKey(accountKeys.publicKey)
        val tor = TorEndpoint("peer.onion", 443)
        val binding = accountSignedDeviceBindingBytes(
            accountId = accountId,
            deviceId = deviceId,
            signingPublicKey = signing.publicKey.bytes,
            encryptionPublicKey = encryption.publicKey.bytes,
            torEndpoint = tor,
            deviceType = DeviceType.DESKTOP,
        )
        val keySignature = crypto.signDetached(accountKeys.privateKey, binding)
        suspend fun event(withSpk: Boolean): GlobalEventPayload.AddDevice = GlobalEventPayload.AddDevice(
            accountId = accountId,
            deviceId = deviceId,
            signingPublicKey = signing.publicKey.bytes,
            encryptionPublicKey = encryption.publicKey.bytes,
            torEndpoint = tor,
            deviceType = DeviceType.DESKTOP,
            keySignature = keySignature,
            signedPreKeyId = if (withSpk) "spk-test" else null,
            signedPreKeyPublicKey = if (withSpk) spk.publicKey.bytes else null,
            signedPreKeySignature = if (withSpk) {
                crypto.signDetached(signing.privateKey, spk.publicKey.bytes)
            } else {
                null
            },
        )
        assertContentEquals(event(false).bindingBytes(), event(true).bindingBytes())
    }

    @Test
    fun addDevice_spk_signature_verifies_under_device_key() = runTest {
        val event = sampleAddDevice(withSpk = true)
        assertTrue(
            crypto.verifyDetached(
                SigningPublicKey(event.signingPublicKey),
                event.signedPreKeyPublicKey!!,
                event.signedPreKeySignature!!,
            ),
        )
    }

    private fun rawSetSignedPreKey(publicKey: ByteArray, signature: ByteArray): ByteArray {
        val writer = ByteWriter(1 + 8 + publicKey.size + signature.size)
        writer.writeByte(GlobalEventKind.SET_SIGNED_PRE_KEY.wireValue)
        writer.writeByteArray(publicKey)
        writer.writeByteArray(signature)
        return writer.toByteArray()
    }

    @Test
    fun setSignedPreKey_encodeDecode_roundTrip() = runTest {
        val spk = crypto.generateEncryptionKeyPair()
        val signing = crypto.generateSigningKeyPair()
        val original = GlobalEventPayload.SetSignedPreKey(
            publicKey = spk.publicKey.bytes,
            signature = crypto.signDetached(signing.privateKey, spk.publicKey.bytes),
        )
        val decoded = GlobalEventPayload.SetSignedPreKey.decode(original.encode())
        assertEquals(original, decoded)
        assertEquals(GlobalEventKind.SET_SIGNED_PRE_KEY, decoded.kind)
        assertEquals(original, GlobalEventPayload.decode(original.encode()))
    }

    @Test
    fun setSignedPreKey_init_rejectsEmptyOrOversizeFields() {
        val ok = ByteArray(32) { 1 }
        assertFailsWith<IllegalArgumentException> { GlobalEventPayload.SetSignedPreKey(ByteArray(0), ok) }
        assertFailsWith<IllegalArgumentException> { GlobalEventPayload.SetSignedPreKey(ok, ByteArray(0)) }
        val tooLong = ByteArray(GlobalEventPayload.SetSignedPreKey.MAX_KEY_BYTES + 1)
        assertFailsWith<IllegalArgumentException> { GlobalEventPayload.SetSignedPreKey(tooLong, ok) }
        assertFailsWith<IllegalArgumentException> { GlobalEventPayload.SetSignedPreKey(ok, tooLong) }
    }

    @Test
    fun setSignedPreKey_decode_rejectsOversizeAndEmptyFields() {
        val ok = ByteArray(32) { 1 }
        val tooLong = ByteArray(GlobalEventPayload.SetSignedPreKey.MAX_KEY_BYTES + 1)
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.SetSignedPreKey.decode(rawSetSignedPreKey(tooLong, ok))
        }
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.SetSignedPreKey.decode(rawSetSignedPreKey(ok, tooLong))
        }
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.SetSignedPreKey.decode(rawSetSignedPreKey(ByteArray(0), ok))
        }
        assertFailsWith<IllegalArgumentException> {
            GlobalEventPayload.SetSignedPreKey.decode(rawSetSignedPreKey(ok, ByteArray(0)))
        }
    }

    @Test
    fun setSignedPreKey_decode_rejectsTrailingBytes() {
        val ok = ByteArray(32) { 1 }
        val bytes = GlobalEventPayload.SetSignedPreKey(ok, ok).encode() + byteArrayOf(0)
        assertFailsWith<IllegalArgumentException> { GlobalEventPayload.SetSignedPreKey.decode(bytes) }
    }

    private val extensionBlock = byteArrayOf(0, 1, 0x40, 0x00, 0, 2, 7, 9)
    private val unknownTags = listOf(WireExtension(0x4000, byteArrayOf(7, 9)))

    private suspend fun everyKind(): List<GlobalEventPayload> {
        val key = ByteArray(32) { 1 }
        val device = sampleAddDevice(withSpk = true)
        return listOf(
            GlobalEventPayload.AddAccount(AccountId("acc"), key, "Name"),
            device,
            GlobalEventPayload.GrantAdmin(AccountId("acc")),
            GlobalEventPayload.RemoveAdmin(AccountId("acc")),
            GlobalEventPayload.RemoveAccount(AccountId("acc"), AccountId("next")),
            GlobalEventPayload.RemoveDevice(device.deviceId),
            GlobalEventPayload.SetSignedPreKey(key, key),
            GlobalEventPayload.UpdateAccountMetadata(listOf(MetadataEntry("name", "Ada")), emptyList()),
            GlobalEventPayload.SetDeviceServices(listOf(DeviceService.IceServer(listOf("turn:relay.example:3478"), "user", "secret"))),
            GlobalEventPayload.SetNetworkPolicySource("https://example.org/network.toml"),
            GlobalEventPayload.SetNetworkPolicySource(""),
            GlobalEventPayload.SetDeviceServices(
                listOf(DeviceService.PushGateway(null, ByteArray(P256_UNCOMPRESSED_POINT_BYTES) { 4 })),
            ),
            GlobalEventPayload.SetPushTarget(PushTarget.Fcm(device.deviceId, "token")),
        )
    }

    private fun GlobalEventPayload.unknownExtensions(): List<WireExtension> = when (this) {
        is GlobalEventPayload.AddAccount -> unknownExtensions
        is GlobalEventPayload.AddDevice -> unknownExtensions
        is GlobalEventPayload.GrantAdmin -> unknownExtensions
        is GlobalEventPayload.RemoveAdmin -> unknownExtensions
        is GlobalEventPayload.RemoveAccount -> unknownExtensions
        is GlobalEventPayload.RemoveDevice -> unknownExtensions
        is GlobalEventPayload.SetSignedPreKey -> unknownExtensions
        is GlobalEventPayload.SetDeviceServices -> unknownExtensions
        is GlobalEventPayload.SetNetworkPolicySource -> unknownExtensions
        is GlobalEventPayload.UpdateAccountMetadata -> unknownExtensions
        is GlobalEventPayload.SetDeviceServices -> unknownExtensions
        is GlobalEventPayload.SetPushTarget -> unknownExtensions
        is GlobalEventPayload.Unknown -> error("not a known kind")
    }

    @Test
    fun decode_unknownKindByte_yieldsUnknownThatEncodesBack() {
        val bytes = byteArrayOf(0x55, 1, 2, 3)

        val decoded = GlobalEventPayload.decode(bytes)

        assertIs<GlobalEventPayload.Unknown>(decoded)
        assertEquals(0x55.toByte(), decoded.kindWire)
        assertContentEquals(bytes, decoded.encode())
        assertEquals(GlobalEventPayload.Unknown(0x55, bytes), decoded)
    }

    @Test
    fun decode_bodyWithUnknownExtensions_roundTripsByteForByte() = runTest {
        everyKind().forEach { event ->
            val bytes = event.encode() + extensionBlock

            val decoded = GlobalEventPayload.decode(bytes)

            assertContentEquals(bytes, decoded.encode(), event::class.simpleName)
            assertEquals(unknownTags, decoded.unknownExtensions(), event::class.simpleName)
        }
    }

    @Test
    fun decode_bodyWithoutExtensionBlock_hasNoUnknownExtensions() = runTest {
        everyKind().forEach { event ->
            val decoded = GlobalEventPayload.decode(event.encode())

            assertEquals(emptyList(), decoded.unknownExtensions(), event::class.simpleName)
            assertContentEquals(event.encode(), decoded.encode(), event::class.simpleName)
        }
    }

    @Test
    fun decode_explicitEmptyExtensionBlock_fails() = runTest {
        everyKind().forEach { event ->
            assertFailsWith<IllegalArgumentException>(event::class.simpleName) {
                GlobalEventPayload.decode(event.encode() + byteArrayOf(0, 0))
            }
        }
    }

    private val fileA = FileId("a".repeat(64))
    private val fileB = FileId("b".repeat(64))

    @Test
    fun updateAccountMetadata_nameFieldsAndBothHotMedia_roundTrip() {
        val original = GlobalEventPayload.UpdateAccountMetadata(
            entries = listOf(
                MetadataEntry("name", "Ada Lovelace"),
                MetadataEntry("bio", "Analyst"),
                MetadataEntry("site", "example.org"),
            ),
            media = listOf(
                MediaEntry("avatar", MediaRef(fileA, "image/png", 2048L, MediaSize(64, 64))),
                MediaEntry("bg", MediaRef(fileB, "image/jpeg", 4096L, null)),
            ),
        )

        val decoded = GlobalEventPayload.UpdateAccountMetadata.decode(original.encode())

        assertEquals(original, decoded)
        assertContentEquals(original.encode(), decoded.encode())
    }

    @Test
    fun updateAccountMetadata_unknownMediaKeyWithUnknownExtensions_reencodesByteIdentical() {
        val unknownRefExtension = WireExtension(0x4001, byteArrayOf(3, 1, 4))
        val original = GlobalEventPayload.UpdateAccountMetadata(
            entries = emptyList(),
            media = listOf(
                MediaEntry(
                    "poster",
                    MediaRef(
                        fileId = fileA,
                        mimeType = "image/webp",
                        totalBytes = 10L,
                        pixelSize = MediaSize(8, 9),
                        unknownExtensions = listOf(unknownRefExtension),
                    ),
                ),
            ),
        )
        val bytes = original.encode()

        val decoded = GlobalEventPayload.decode(bytes)

        assertIs<GlobalEventPayload.UpdateAccountMetadata>(decoded)
        assertEquals(original, decoded)
        assertContentEquals(bytes, decoded.encode())
        assertEquals(listOf(unknownRefExtension), decoded.media.single().ref?.unknownExtensions)
    }
}
