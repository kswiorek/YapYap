package org.yapyap.transport.push

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDSA
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.coroutines.CancellationException
import org.yapyap.protocol.envelopes.requireP256Point

/**
 * A push gateway's VAPID key pair (RFC 8292): a P-256 key the gateway generates itself, with no outside account. The
 * public key goes on the chain in the gateway's push-gateway entry and into each VAPID `Authorization` header; the
 * private key stays in the keyring (`KeySlot.PushGatewayVapidPrivate`, as PKCS#8 DER from [encodePrivateKey]).
 *
 * [toString] prints only a prefix of the public key.
 */
internal class VapidKeyPair private constructor(
    publicKey: ByteArray,
    private val privateKey: ECDSA.PrivateKey,
) {
    private val publicKeyBytes: ByteArray = publicKey.copyOf()

    init {
        requireP256Point("VAPID public key", publicKeyBytes)
    }

    /** The uncompressed P-256 point. */
    val publicKey: ByteArray get() = publicKeyBytes.copyOf()

    /** ES256: ECDSA P-256 with SHA-256 over [data], as the JWT's raw `r || s`. */
    suspend fun sign(data: ByteArray): ByteArray =
        privateKey.signatureGenerator(SHA256, ECDSA.SignatureFormat.RAW).generateSignature(data)

    /** The private key as PKCS#8 DER, the keyring's form. */
    suspend fun encodePrivateKey(): ByteArray = privateKey.encodeToByteArray(EC.PrivateKey.Format.DER)

    override fun toString(): String =
        "VapidKeyPair(publicKey=" +
                publicKeyBytes.take(4).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') } +
                "…)"

    companion object {
        suspend fun generate(provider: CryptographyProvider = CryptographyProvider.Default): VapidKeyPair {
            val keyPair = provider.get(ECDSA).keyPairGenerator(EC.Curve.P256).generateKey()
            return VapidKeyPair(keyPair.publicKey.encodeToByteArray(EC.PublicKey.Format.RAW), keyPair.privateKey)
        }

        /**
         * The pair whose private key is [pkcs8], as [encodePrivateKey] wrote it; the public key is derived from it.
         *
         * @throws IllegalArgumentException when [pkcs8] is not a P-256 private key. The message never quotes it.
         */
        suspend fun decodePrivateKey(
            pkcs8: ByteArray,
            provider: CryptographyProvider = CryptographyProvider.Default,
        ): VapidKeyPair = try {
            val privateKey = provider.get(ECDSA).privateKeyDecoder(EC.Curve.P256)
                .decodeFromByteArray(EC.PrivateKey.Format.DER, pkcs8)
            VapidKeyPair(privateKey.getPublicKey().encodeToByteArray(EC.PublicKey.Format.RAW), privateKey)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw IllegalArgumentException("VAPID private key is not a PKCS#8 P-256 key")
        }
    }
}
