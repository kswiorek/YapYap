package org.yapyap.crypto.identity

import org.yapyap.crypto.CryptoException
import org.yapyap.crypto.keys.SigningPrivateKey
import kotlin.io.encoding.Base64

/**
 * Versioned recovery-code codec for the account signing private key.
 *
 * Current format (`YYR2`, what [encode] writes): `YYR2.<url-safe-b64(privateKey)>`. It carries no display name;
 * a recovered account is seeded with a placeholder until the first GLOBAL fold commit.
 *
 * Legacy format (`YYR1`, still accepted by [decode]): `YYR1.<url-safe-b64(displayNameUtf8)>.<url-safe-b64(privateKey)>`.
 * Its embedded name seeds the pre-sync account row.
 *
 * Admin status is intentionally omitted — mesh/roster is authoritative.
 */
internal object AccountRecoveryKeyCodec {
    private const val CURRENT_PREFIX = "YYR2"
    private const val LEGACY_PREFIX = "YYR1"
    private val b64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    fun encode(privateSigningKey: SigningPrivateKey): String {
        require(privateSigningKey.bytes.isNotEmpty()) { "privateSigningKey must not be empty" }
        return "$CURRENT_PREFIX.${b64.encode(privateSigningKey.bytes)}"
    }

    fun decode(recoveryKey: String): AccountRecoveryMaterial {
        val parts = recoveryKey.trim().split('.')
        return when (parts[0]) {
            CURRENT_PREFIX -> {
                if (parts.size != 2) {
                    throw CryptoException.InvalidRecoveryKey("Expected $CURRENT_PREFIX.<privateKey>")
                }
                AccountRecoveryMaterial(displayName = null, privateSigningKey = decodePrivateKey(parts[1]))
            }

            LEGACY_PREFIX -> {
                if (parts.size != 3) {
                    throw CryptoException.InvalidRecoveryKey("Expected $LEGACY_PREFIX.<displayName>.<privateKey>")
                }
                val displayName = runCatching { b64.decode(parts[1]).decodeToString() }
                    .getOrElse { throw CryptoException.InvalidRecoveryKey("Invalid displayName encoding") }
                if (displayName.isBlank()) {
                    throw CryptoException.InvalidRecoveryKey("displayName must not be blank")
                }
                AccountRecoveryMaterial(displayName = displayName, privateSigningKey = decodePrivateKey(parts[2]))
            }

            else -> throw CryptoException.InvalidRecoveryKey("Expected $CURRENT_PREFIX.<privateKey>")
        }
    }

    private fun decodePrivateKey(encoded: String): SigningPrivateKey {
        val bytes = runCatching { b64.decode(encoded) }
            .getOrElse { throw CryptoException.InvalidRecoveryKey("Invalid private key encoding") }
        if (bytes.isEmpty()) {
            throw CryptoException.InvalidRecoveryKey("private key must not be empty")
        }
        return SigningPrivateKey(bytes)
    }
}

/**
 * Decoded recovery material. [displayName] is `null` for `YYR2` codes, which carry no name, and the embedded
 * name for legacy `YYR1` codes.
 */
internal data class AccountRecoveryMaterial(
    val displayName: String?,
    val privateSigningKey: SigningPrivateKey,
)
