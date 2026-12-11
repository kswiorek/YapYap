package org.yapyap.crypto.identity

import org.yapyap.crypto.CryptoException
import org.yapyap.crypto.keys.SigningPrivateKey
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountRecoveryKeyCodecTest {

    private val b64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
    private val keyBytes = byteArrayOf(1, 2, 3, 4, -5, -6, -7, -8)

    @Test
    fun encode_privateKey_writesYyr2WithKeyOnly() {
        val recoveryKey = AccountRecoveryKeyCodec.encode(SigningPrivateKey(keyBytes))

        assertTrue(recoveryKey.startsWith("YYR2."))
        assertEquals(2, recoveryKey.split('.').size)
    }

    @Test
    fun decode_encodedYyr2Key_roundTripsKeyWithoutDisplayName() {
        val material = AccountRecoveryKeyCodec.decode(AccountRecoveryKeyCodec.encode(SigningPrivateKey(keyBytes)))

        assertNull(material.displayName)
        assertContentEquals(keyBytes, material.privateSigningKey.bytes)
    }

    @Test
    fun decode_legacyYyr1Code_returnsEmbeddedDisplayName() {
        val material = AccountRecoveryKeyCodec.decode(legacyYyr1("Legacy Name", keyBytes))

        assertEquals("Legacy Name", material.displayName)
        assertContentEquals(keyBytes, material.privateSigningKey.bytes)
    }

    @Test
    fun decode_surroundingWhitespace_isTrimmed() {
        val material =
            AccountRecoveryKeyCodec.decode("  ${AccountRecoveryKeyCodec.encode(SigningPrivateKey(keyBytes))}\n")

        assertContentEquals(keyBytes, material.privateSigningKey.bytes)
    }

    @Test
    fun decode_garbageShapes_throwInvalidRecoveryKey() {
        val malformed = listOf(
            "",
            "not-a-recovery-key",
            "YYR3.abc",
            "YYR2",
            "YYR2.",
            "YYR2.${b64.encode(keyBytes)}.extra",
            "YYR2.!!!not-base64!!!",
            "YYR1.only-one-part",
            "YYR1.${b64.encode("Name".encodeToByteArray())}.",
            "YYR1.${b64.encode("Name".encodeToByteArray())}.${b64.encode(keyBytes)}.extra",
            "YYR1..${b64.encode(keyBytes)}",
            legacyYyr1("   ", keyBytes),
            "YYR1.!!!.${b64.encode(keyBytes)}",
        )

        malformed.forEach { recoveryKey ->
            assertFailsWith<CryptoException.InvalidRecoveryKey>(recoveryKey) {
                AccountRecoveryKeyCodec.decode(recoveryKey)
            }
        }
    }

    private fun legacyYyr1(displayName: String, key: ByteArray): String =
        "YYR1.${b64.encode(displayName.encodeToByteArray())}.${b64.encode(key)}"
}
