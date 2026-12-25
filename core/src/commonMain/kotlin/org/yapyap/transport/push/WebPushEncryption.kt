package org.yapyap.transport.push

import dev.whyoleg.cryptography.BinarySize.Companion.bytes
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.DelicateCryptographyApi
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDH
import dev.whyoleg.cryptography.algorithms.HKDF
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.random.CryptographyRandom
import org.yapyap.protocol.envelopes.P256_UNCOMPRESSED_POINT_BYTES
import org.yapyap.protocol.envelopes.WEB_PUSH_AUTH_SECRET_BYTES
import org.yapyap.protocol.envelopes.requireP256Point
import kotlin.random.Random

/** What a sender needs to encrypt to a WebPush receiver: its `p256dh` key and `auth` secret. */
internal class WebPushReceiverKeys(val publicKey: ByteArray, val authSecret: ByteArray)

/**
 * WebPush message encryption (RFC 8291) in the `aes128gcm` content coding (RFC 8188), as one record.
 *
 * The sender makes a fresh P-256 key pair and salt per message. The ECDH secret with the receiver's `p256dh` key,
 * mixed with its `auth` secret, keys AES-128-GCM. The body is the coding header (salt, record size, the sender's
 * public key) followed by the record: the plaintext, the `0x02` last-record delimiter, no padding, and the tag.
 */
internal class WebPushEncryption(
    private val provider: CryptographyProvider = CryptographyProvider.Default,
    private val random: Random = CryptographyRandom.Default,
) {
    /** The public key and auth secret of a new receiver that keeps no private key, since nothing reads what it gets. */
    suspend fun newReceiverKeys(): WebPushReceiverKeys = WebPushReceiverKeys(
        publicKey = provider.get(ECDH).keyPairGenerator(EC.Curve.P256).generateKey()
            .publicKey.encodeToByteArray(EC.PublicKey.Format.RAW),
        authSecret = random.nextBytes(WEB_PUSH_AUTH_SECRET_BYTES),
    )

    /** The `aes128gcm` body carrying [plaintext] for the receiver with [receiverPublicKey] and [authSecret]. */
    suspend fun encrypt(plaintext: ByteArray, receiverPublicKey: ByteArray, authSecret: ByteArray): ByteArray {
        val ephemeral = provider.get(ECDH).keyPairGenerator(EC.Curve.P256).generateKey()
        return encrypt(
            plaintext = plaintext,
            receiverPublicKey = receiverPublicKey,
            authSecret = authSecret,
            senderPrivateKey = ephemeral.privateKey,
            senderPublicKey = ephemeral.publicKey.encodeToByteArray(EC.PublicKey.Format.RAW),
            salt = random.nextBytes(SALT_BYTES),
        )
    }

    /**
     * [encrypt] with the sender's key pair and salt given: RFC 8291's Appendix A checks this.
     *
     * The GCM nonce is set by hand, which the library marks delicate: RFC 8291 derives it from the per-message salt,
     * and the content key is used for this one record only.
     */
    @OptIn(DelicateCryptographyApi::class)
    suspend fun encrypt(
        plaintext: ByteArray,
        receiverPublicKey: ByteArray,
        authSecret: ByteArray,
        senderPrivateKey: ECDH.PrivateKey,
        senderPublicKey: ByteArray,
        salt: ByteArray,
    ): ByteArray {
        require(plaintext.size <= MAX_PLAINTEXT_BYTES) { "WebPush plaintext exceeds $MAX_PLAINTEXT_BYTES bytes" }
        requireP256Point("receiver public key", receiverPublicKey)
        requireP256Point("sender public key", senderPublicKey)
        require(authSecret.size == WEB_PUSH_AUTH_SECRET_BYTES) {
            "auth secret must be $WEB_PUSH_AUTH_SECRET_BYTES bytes"
        }
        require(salt.size == SALT_BYTES) { "salt must be $SALT_BYTES bytes" }

        val receiverKey = provider.get(ECDH).publicKeyDecoder(EC.Curve.P256)
            .decodeFromByteArray(EC.PublicKey.Format.RAW, receiverPublicKey)
        val ecdhSecret = senderPrivateKey.sharedSecretGenerator().generateSharedSecretToByteArray(receiverKey)
        val keyInfo = KEY_INFO_LABEL + byteArrayOf(0) + receiverPublicKey + senderPublicKey
        val ikm = hkdf(salt = authSecret, ikm = ecdhSecret, info = keyInfo, outputBytes = IKM_BYTES)
        val contentKey = hkdf(salt = salt, ikm = ikm, info = CEK_INFO, outputBytes = CEK_BYTES)
        val nonce = hkdf(salt = salt, ikm = ikm, info = NONCE_INFO, outputBytes = NONCE_BYTES)

        val record = provider.get(AES.GCM).keyDecoder().decodeFromByteArray(AES.Key.Format.RAW, contentKey)
            .cipher().encryptWithIv(nonce, plaintext + LAST_RECORD_DELIMITER)
        return header(salt, senderPublicKey) + record
    }

    private suspend fun hkdf(salt: ByteArray, ikm: ByteArray, info: ByteArray, outputBytes: Int): ByteArray =
        provider.get(HKDF).secretDerivation(SHA256, outputBytes.bytes, salt, info).deriveSecretToByteArray(ikm)

    /** RFC 8188 §2.1: `salt (16) || rs (uint32) || idlen (1) || keyid`, the keyid being the sender's public key. */
    private fun header(salt: ByteArray, senderPublicKey: ByteArray): ByteArray =
        salt + byteArrayOf(
            (RECORD_SIZE ushr 24).toByte(),
            (RECORD_SIZE ushr 16).toByte(),
            (RECORD_SIZE ushr 8).toByte(),
            RECORD_SIZE.toByte(),
            senderPublicKey.size.toByte(),
        ) + senderPublicKey

    companion object {
        const val SALT_BYTES: Int = 16

        /**
         * The `rs` the header states. RFC 8291 §4 sends one record, so `rs` only has to exceed the plaintext, the
         * delimiter and the tag; this is the RFC's own example value, and the 4096-byte payload every push service
         * accepts (RFC 8030 §7.2).
         */
        const val RECORD_SIZE: Int = 4096

        const val HEADER_BYTES: Int = SALT_BYTES + 4 + 1 + P256_UNCOMPRESSED_POINT_BYTES
        const val TAG_BYTES: Int = 16

        /**
         * The largest plaintext whose body fits the 4096 bytes every push service accepts: the header, the
         * delimiter and the tag come off.
         */
        const val MAX_PLAINTEXT_BYTES: Int = RECORD_SIZE - HEADER_BYTES - 1 - TAG_BYTES

        private const val IKM_BYTES = 32
        private const val CEK_BYTES = 16
        private const val NONCE_BYTES = 12
        private val KEY_INFO_LABEL = "WebPush: info".encodeToByteArray()
        private val CEK_INFO = "Content-Encoding: aes128gcm".encodeToByteArray() + byteArrayOf(0)
        private val NONCE_INFO = "Content-Encoding: nonce".encodeToByteArray() + byteArrayOf(0)
        private val LAST_RECORD_DELIMITER = byteArrayOf(2)
    }
}
