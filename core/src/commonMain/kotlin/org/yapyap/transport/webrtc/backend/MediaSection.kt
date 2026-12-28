package org.yapyap.transport.webrtc.backend

/**
 * One media section of a session description, from its `m=` line on: the [kind] that line names, its `a=mid`, the track of its
 * `a=msid:<stream> <track>`, and its [text] exactly as it stands there.
 */
internal data class MediaSection(val kind: String, val mid: String?, val trackId: String?, val text: String)

/** The media sections of [sdp], in order; their texts are all of it but the session's own lines at the start. */
internal fun mediaSections(sdp: String): List<MediaSection> =
    sdp.split(SECTION_START).filter { it.startsWith("m=") }.map { text ->
        val lines = text.lines()
        fun attribute(name: String): String? = lines.firstOrNull { it.startsWith("a=$name:") }?.substringAfter(':')?.trim()
        MediaSection(
            kind = lines.first().removePrefix("m=").substringBefore(' ').trim(),
            mid = attribute("mid"),
            trackId = attribute("msid")?.split(' ')?.getOrNull(1)?.takeIf { it.isNotEmpty() },
            text = text,
        )
    }

private val SECTION_START = Regex("(?m)^(?=m=)")
