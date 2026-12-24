package org.yapyap.transport.tor

import org.yapyap.transport.tor.backend.TorStartTranscript
import kotlin.test.Test
import kotlin.test.assertEquals

class TorStartTranscriptTest {
    @Test
    fun text_moreLinesThanTheLimit_keepsTheLastOnes() {
        val transcript = TorStartTranscript(maxLines = 3)
        transcript.add("one")
        transcript.add("two\nthree")
        transcript.add("four")

        assertEquals("\n    two\n    three\n    four", transcript.text())
    }
}
