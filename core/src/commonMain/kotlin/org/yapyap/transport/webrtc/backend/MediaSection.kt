package org.yapyap.transport.webrtc.backend

/** A media section of a session description, [text] from its `m=` line up to the next section's. */
internal class MediaSection(val text: String) {
    /** What it carries: `audio`, `video` or `application`. */
    val kind: String = text.removePrefix("m=").substringBefore(' ').trim()

    val mid: String? = attribute("mid")

    /** The id the description's owner gave the track it sends here (`a=msid:<stream> <track>`); null without one. */
    val trackId: String? = attribute("msid")?.split(' ')?.getOrNull(1)?.takeIf { it.isNotEmpty() }

    private fun attribute(name: String): String? =
        text.lineSequence().firstOrNull { it.startsWith("a=$name:") }?.substringAfter(':')?.trim()
}

/** The media sections of [sdp], in order. */
internal fun mediaSections(sdp: String): List<MediaSection> =
    sdp.split(SECTION_START).filter { it.startsWith("m=") }.map(::MediaSection)

private val SECTION_START = Regex("(?m)^(?=m=)")
