package org.yapyap.transport.push

import kotlinx.serialization.json.JsonObject
import org.yapyap.protocol.Base64Url

/**
 * The compact JWT form (RFC 7515/7519) the FCM sender signs Google's service-account assertion in
 * (RS256). Unpadded base64url, as JWTs and WebPush keys use.
 */
internal object PushJwt {
    val base64Url = Base64Url.unpadded

    /** `base64url(header).base64url(claims)`: the bytes the signature covers. */
    fun signingInput(header: JsonObject, claims: JsonObject): String =
        base64Url.encode(header.toString().encodeToByteArray()) + "." +
                base64Url.encode(claims.toString().encodeToByteArray())

    fun token(signingInput: String, signature: ByteArray): String = signingInput + "." + base64Url.encode(signature)
}
