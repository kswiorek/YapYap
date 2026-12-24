package org.yapyap.transport.push

// The push senders' vocabulary (docs/modules/mobile/push-notifications.md §2).

/**
 * What one push send ended in. A send never throws for an HTTP or network failure: each one is a value here.
 *
 * No result carries a token, an endpoint or a response body, since a token or endpoint lets its holder push to the
 * device. A [Rejected] or [TransientFailure] detail is a short code: an FCM error code (`INVALID_ARGUMENT`), or the
 * class of a network exception, whose message can quote the URL.
 */
internal sealed interface PushSendResult {
    /** The push service accepted the wake. */
    data object Delivered : PushSendResult

    /**
     * The target cannot be pushed with this token or endpoint again, until the device publishes a new one:
     * FCM `UNREGISTERED` (404), or `SENDER_ID_MISMATCH` (403, the token belongs to another Firebase project), and a
     * WebPush 404 or 410. Also a WebPush endpoint that never works from here: not a URL, not on the public internet,
     * or with a key that is no point on the curve.
     */
    data object TokenUnregistered : PushSendResult

    /**
     * Our own credentials were refused: Google refused the service account's assertion, FCM answered 401 to a
     * freshly minted access token, or 403 for anything but a sender mismatch (the account lacks the FCM role). A
     * WebPush 401 or 403 means the endpoint wants a sender key (VAPID), which this app doesn't use.
     */
    data object AuthFailed : PushSendResult

    /** The push service is rate-limiting us (429). */
    data object QuotaExceeded : PushSendResult

    /** The push service refused this request as malformed or too large (another 4xx); sending it again won't help. */
    data class Rejected(val statusCode: Int, val detail: String?) : PushSendResult

    /** A 5xx, an unreadable answer, or no answer at all ([statusCode] null). A later wake may get through. */
    data class TransientFailure(val statusCode: Int?, val detail: String?) : PushSendResult
}

/** One HTTP exchange of a push sender ([pushHttpExchange]): the answer, or why there was none. */
internal sealed interface PushHttpExchange {
    class Answered(val status: Int, val body: String) : PushHttpExchange

    class Failed(val result: PushSendResult) : PushHttpExchange
}

/**
 * The HTTP status → [PushSendResult] table both push senders share. A sender passes its own status policy:
 * [tokenUnregisteredStatuses] besides the common 404, and [senderMismatch] when FCM's error code says the token
 * belongs to another project.
 */
internal fun pushSendResultFor(
    status: Int,
    detail: String? = null,
    tokenUnregisteredStatuses: Set<Int> = setOf(404),
    senderMismatch: Boolean = false,
): PushSendResult = when {
    status in 200..299 -> PushSendResult.Delivered
    status in tokenUnregisteredStatuses || senderMismatch -> PushSendResult.TokenUnregistered
    status == 401 || status == 403 -> PushSendResult.AuthFailed
    status == 429 -> PushSendResult.QuotaExceeded
    status in 400..499 -> PushSendResult.Rejected(status, detail)
    else -> PushSendResult.TransientFailure(status, detail)
}
