package org.yapyap.transport.push

import kotlinx.serialization.json.JsonObject
import kotlin.io.encoding.Base64

/**
 * The compact JWT form (RFC 7515/7519) both push senders sign: Google's service-account assertion (RS256) and the
 * VAPID token (ES256, RFC 8292). Unpadded base64url, as JWTs and WebPush keys use.
 */
internal object PushJwt {
    val base64Url: Base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    /** `base64url(header).base64url(claims)`: the bytes the signature covers. */
    fun signingInput(header: JsonObject, claims: JsonObject): String =
        base64Url.encode(header.toString().encodeToByteArray()) + "." +
                base64Url.encode(claims.toString().encodeToByteArray())

    fun token(signingInput: String, signature: ByteArray): String = signingInput + "." + base64Url.encode(signature)
}
