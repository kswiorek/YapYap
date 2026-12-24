package org.yapyap.protocol

import kotlin.io.encoding.Base64

/** The project's one set of base64url encodings (RFC 4648 §5), with the padding each wire or file format uses. */
public object Base64Url {
    /** Padded base64url, for the app's own registration file. */
    public val padded: Base64 = Base64.UrlSafe

    /** Unpadded base64url, for JWTs and published keys. */
    public val unpadded: Base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    /** Base64url as a distributor may send its keys: padding is optional on decode. */
    public val optionalPadding: Base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
}
