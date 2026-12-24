package org.yapyap.transport.tor.backend

import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized

/** The last [maxLines] messages of a daemon start; kmp-tor adds them from its own threads. */
@OptIn(InternalCoroutinesApi::class)
internal class TorStartTranscript(private val maxLines: Int) {
    private val lock = SynchronizedObject()
    private val lines = ArrayDeque<String>()

    fun add(message: String) = synchronized(lock) {
        lines.addAll(message.lines())
        while (lines.size > maxLines) lines.removeFirst()
    }

    fun text(): String = synchronized(lock) { lines.joinToString(separator = "") { "\n    $it" } }
}
