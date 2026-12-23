package org.yapyap.transport.push

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.RSA
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A push gateway's Firebase service account: the key JSON Google issues for it, which the gateway keeps in its
 * services file and never shares. [parse] reads the four fields the FCM sender
 * uses and decodes the private key, so an unusable file is refused before anything is stored or sent.
 *
 * The private key never leaves this object: [sign] uses it, and [toString] names only the project and the account.
 */
internal class FcmServiceAccount private constructor(
    val projectId: String,
    val clientEmail: String,
    /** Google's OAuth2 token endpoint for this account: where [DefaultFcmClient] exchanges its assertion. */
    val tokenUri: String,
    private val privateKey: RSA.PKCS1.PrivateKey,
    /** [privateKey] as the file has it, only to tell a replaced key of the same account. */
    private val pem: String,
) {
    /** RS256: RSASSA-PKCS1-v1_5 with SHA-256 over [data]. */
    suspend fun sign(data: ByteArray): ByteArray = privateKey.signatureGenerator().generateSignature(data)

    /** The same account with the same key, which may use one access token. */
    override fun equals(other: Any?): Boolean =
        other is FcmServiceAccount && projectId == other.projectId && clientEmail == other.clientEmail &&
            tokenUri == other.tokenUri && pem == other.pem

    override fun hashCode(): Int = clientEmail.hashCode()

    override fun toString(): String = "FcmServiceAccount(projectId=$projectId, clientEmail=$clientEmail)"

    companion object {
        /**
         * The service account in [json], Google's key file (`"type": "service_account"`).
         *
         * @throws IllegalArgumentException naming the field that is missing or unusable. The message never quotes
         *   the input: the file holds the private key.
         */
        suspend fun parse(
            json: String,
            provider: CryptographyProvider = CryptographyProvider.Default,
        ): FcmServiceAccount {
            val root = parseJsonObject(json)
                ?: throw IllegalArgumentException("service account JSON is not a JSON object")
            require(root.text("type") == "service_account") { "service account JSON: type is not service_account" }
            val projectId = root.requireText("project_id")
            val clientEmail = root.requireText("client_email")
            val tokenUri = root.requireText("token_uri")
            require(tokenUri.startsWith("https://")) { "service account JSON: token_uri is not an https URL" }
            val pem = root.requireText("private_key")
            val privateKey = try {
                provider.get(RSA.PKCS1).privateKeyDecoder(SHA256)
                    .decodeFromByteArray(RSA.PrivateKey.Format.PEM, pem.encodeToByteArray())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw IllegalArgumentException("service account JSON: private_key is not a PKCS#8 PEM RSA key")
            }
            return FcmServiceAccount(projectId, clientEmail, tokenUri, privateKey, pem)
        }

        private fun JsonObject.text(field: String): String? =
            (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun JsonObject.requireText(field: String): String =
            text(field)?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("service account JSON: $field is missing")
    }
}
