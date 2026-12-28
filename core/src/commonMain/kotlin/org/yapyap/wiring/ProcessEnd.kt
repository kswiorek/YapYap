package org.yapyap.wiring

import kotlin.time.Instant

/**
 * How the system says an earlier run of the app ended: [reason] in its own words, more [details], and what it kept of a
 * freeze's stack in [trace].
 */
internal data class ProcessEnd(
    val at: Instant,
    val reason: String,
    val details: Map<String, Any?>,
    val trace: String?,
)
