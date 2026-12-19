package org.yapyap.transport.push

import dev.whyoleg.cryptography.BinarySize.Companion.bits
import dev.whyoleg.cryptography.BinarySize.Companion.bytes
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.DelicateCryptographyApi
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDH
import dev.whyoleg.cryptography.algorithms.HKDF
import dev.whyoleg.cryptography.algorithms.RSA
import dev.whyoleg.cryptography.algorithms.SHA256
import io.ktor.client.request.HttpRequestData
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertNotNull

// Fixtures for the push senders' tests. Keys are generated at run time: no private key or service-account file is
// committed, so nothing here looks like a leaked credential.

private val provider = CryptographyProvider.Default
private val rsaLock = Mutex()
private var rsaKeyPair: RSA.PKCS1.KeyPair? = null

/** One RSA key pair for every test in the run: generating a 2048-bit key takes a while. */
internal suspend fun testRsaKeyPair(): RSA.PKCS1.KeyPair = rsaLock.withLock {
    rsaKeyPair ?: provider.get(RSA.PKCS1).keyPairGenerator(keySize = 2048.bits, digest = SHA256).generateKey()
        .also { rsaKeyPair = it }
}

internal const val TEST_PROJECT_ID = "yapyap-push"
internal const val TEST_CLIENT_EMAIL = "gateway@yapyap-push.iam.gserviceaccount.com"
internal const val TEST_TOKEN_URI = "https://oauth2.googleapis.com/token"

/** A service-account key file as Google issues it, with [fields] replacing (or, mapped to null, removing) fields. */
internal suspend fun serviceAccountJson(vararg fields: Pair<String, String?>): String {
    val pem = testRsaKeyPair().privateKey.encodeToByteArray(RSA.PrivateKey.Format.PEM).decodeToString()
    val base = linkedMapOf<String, String?>(
        "type" to "service_account",
        "project_id" to TEST_PROJECT_ID,
        "private_key_id" to "0123456789abcdef0123456789abcdef01234567",
        "private_key" to pem,
        "client_email" to TEST_CLIENT_EMAIL,
        "client_id" to "123456789012345678901",
        "auth_uri" to "https://accounts.google.com/o/oauth2/auth",
        "token_uri" to TEST_TOKEN_URI,
    )
    fields.forEach { (name, value) -> base[name] = value }
    return buildJsonObject {
        base.forEach { (name, value) -> if (value != null) put(name, value) }
    }.toString()
}

internal suspend fun testServiceAccount(): FcmServiceAccount = FcmServiceAccount.parse(serviceAccountJson())

/** A UnifiedPush receiver: the key pair and auth secret its distributor's connector would make. */
internal class WebPushReceiver(val keyPair: ECDH.KeyPair, val publicKey: ByteArray, val authSecret: ByteArray) {
    suspend fun decrypt(body: ByteArray): ByteArray =
        decryptAes128Gcm(body, keyPair.privateKey, publicKey, authSecret)

    companion object {
        suspend fun generate(): WebPushReceiver {
            val keyPair = provider.get(ECDH).keyPairGenerator(EC.Curve.P256).generateKey()
            return WebPushReceiver(
                keyPair = keyPair,
                publicKey = keyPair.publicKey.encodeToByteArray(EC.PublicKey.Format.RAW),
                authSecret = ByteArray(16) { (it * 7 + 3).toByte() },
            )
        }
    }
}

/**
 * The receiving side of RFC 8291, which the senders never need (the UnifiedPush connector decrypts on the phone):
 * it checks a body against the RFC and opens the senders' bodies.
 */
@OptIn(DelicateCryptographyApi::class)
internal suspend fun decryptAes128Gcm(
    body: ByteArray,
    receiverPrivateKey: ECDH.PrivateKey,
    receiverPublicKey: ByteArray,
    authSecret: ByteArray,
): ByteArray {
    val salt = body.copyOfRange(0, 16)
    val keyIdLength = body[20].toInt() and 0xff
    val senderPublicKey = body.copyOfRange(21, 21 + keyIdLength)
    val record = body.copyOfRange(21 + keyIdLength, body.size)
    val senderKey = provider.get(ECDH).publicKeyDecoder(EC.Curve.P256)
        .decodeFromByteArray(EC.PublicKey.Format.RAW, senderPublicKey)
    val ecdhSecret = receiverPrivateKey.sharedSecretGenerator().generateSharedSecretToByteArray(senderKey)
    val keyInfo = "WebPush: info".encodeToByteArray() + byteArrayOf(0) + receiverPublicKey + senderPublicKey
    val ikm = hkdf(authSecret, ecdhSecret, keyInfo, 32)
    val contentKey = hkdf(salt, ikm, "Content-Encoding: aes128gcm".encodeToByteArray() + byteArrayOf(0), 16)
    val nonce = hkdf(salt, ikm, "Content-Encoding: nonce".encodeToByteArray() + byteArrayOf(0), 12)
    val padded = provider.get(AES.GCM).keyDecoder().decodeFromByteArray(AES.Key.Format.RAW, contentKey)
        .cipher().decryptWithIv(nonce, record)
    val delimiter = padded.indexOfLast { it != 0.toByte() }
    check(padded[delimiter] == 2.toByte()) { "not a last record" }
    return padded.copyOfRange(0, delimiter)
}

private suspend fun hkdf(salt: ByteArray, ikm: ByteArray, info: ByteArray, outputBytes: Int): ByteArray =
    provider.get(HKDF).secretDerivation(SHA256, outputBytes.bytes, salt, info).deriveSecretToByteArray(ikm)

/** A compact JWT taken apart. */
internal class DecodedJwt(
    val header: JsonObject,
    val claims: JsonObject,
    val signingInput: ByteArray,
    val signature: ByteArray,
)

internal fun decodeJwt(token: String): DecodedJwt {
    val parts = token.split('.')
    check(parts.size == 3) { "not a compact JWT" }
    return DecodedJwt(
        header = Json.parseToJsonElement(PushJwt.base64Url.decode(parts[0]).decodeToString()).jsonObject,
        claims = Json.parseToJsonElement(PushJwt.base64Url.decode(parts[1]).decodeToString()).jsonObject,
        signingInput = "${parts[0]}.${parts[1]}".encodeToByteArray(),
        signature = PushJwt.base64Url.decode(parts[2]),
    )
}

internal fun requestBody(request: HttpRequestData): ByteArray {
    val content = request.body as? OutgoingContent.ByteArrayContent
    assertNotNull(content, "request body is not a byte array")
    return content.bytes()
}

/** A network failure whose message quotes the URL, as Ktor's own do. */
internal class FakeNetworkException(message: String) : Exception(message)
