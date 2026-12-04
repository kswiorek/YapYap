package org.yapyap.media

import java.util.concurrent.locks.LockSupport

/**
 * Our own capture of what the desktop plays, for a screen share's sound (docs/av/plan.md 3.13): the audio module
 * records only the microphone. Apps are processes: [AudioApp.id] is a process id.
 */
internal interface DesktopAudioCapture {
    /** The processes playing sound now, [own] and the processes it started left out; one entry per process. */
    fun apps(own: ProcessHandle): List<AudioApp>

    /**
     * Starts capturing as [target] says, leaving [own] out; [blocks] gets [BLOCK_BYTES] at a time (10 ms of 48 kHz
     * 16-bit stereo) on a thread of the capture's, until the returned handle is closed. Throws when it cannot start.
     */
    fun start(target: DesktopAudio, own: ProcessHandle, blocks: (ByteArray) -> Unit): AutoCloseable

    companion object {
        /** The capture this OS has: libpulse on Linux, WASAPI process loopback on Windows; null elsewhere. */
        fun forThisPlatform(): DesktopAudioCapture? {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            return when {
                "linux" in os -> PulseDesktopAudio()
                "windows" in os -> WasapiDesktopAudio()
                else -> null
            }
        }
    }
}

internal const val SAMPLE_RATE = 48_000
internal const val CHANNELS = 2
internal const val BLOCK_FRAMES = SAMPLE_RATE / 100
internal const val BLOCK_BYTES = BLOCK_FRAMES * CHANNELS * 2

/**
 * Whether [pid] is YapYap: [own] or a process it started, or another YapYap running on this desktop (the same
 * program: the same launcher, or the same Java main class). Any of them may be playing our call, and capturing it
 * would send the call back to the others.
 */
internal fun isYapYap(pid: Long, own: ProcessHandle): Boolean {
    if (descendsFrom(pid, own.pid())) return true
    val ownInfo = own.info()
    val info = ProcessHandle.of(pid).map { it.info() }.orElse(null) ?: return false
    val command = ownInfo.command().orElse(null) ?: return false
    if (info.command().orElse(null) != command) return false
    val launcher = command.substringAfterLast('/').substringAfterLast('\\').lowercase().removeSuffix(".exe")
    if (launcher != "java" && launcher != "javaw") return true
    val mainClass = System.getProperty("sun.java.command")?.substringBefore(' ') ?: return false
    return info.arguments().orElse(emptyArray()).any { it == mainClass }
}

/** Whether [pid] is [root] or one of the processes it started, as far as their parents are still known. */
internal fun descendsFrom(pid: Long, root: Long): Boolean {
    var process = ProcessHandle.of(pid).orElse(null)
    if (pid == root) return true
    while (process != null) {
        if (process.pid() == root) return true
        process = process.parent().orElse(null)
    }
    return false
}

/**
 * Mixes the inputs' sound into one [BLOCK_BYTES] block every 10 ms on a thread of its own, handing each to
 * [blocks]; silence while no input has any. Each input buffers a little before it plays (and again after running
 * dry), so delivery jitter does not crackle, and keeps at most [MAX_BUFFERED] so a stalled mixer never lags behind.
 */
internal class BlockMixer(private val blocks: (ByteArray) -> Unit) : AutoCloseable {
    private val inputs = mutableListOf<Input>()

    @Volatile
    private var running = true

    private val thread = Thread(::mix, "desktop-audio-mixer").apply {
        isDaemon = true
        start()
    }

    /** A new input; [Input.close] takes it out. */
    fun input(): Input = Input().also { synchronized(inputs) { inputs += it } }

    override fun close() {
        running = false
        thread.join()
    }

    private fun mix() {
        val sum = IntArray(BLOCK_FRAMES * CHANNELS)
        val take = ByteArray(BLOCK_BYTES)
        var deadline = System.nanoTime()
        while (running) {
            sum.fill(0)
            val current = synchronized(inputs) { inputs.toList() }
            for (input in current) {
                if (!input.take(take)) continue
                for (i in sum.indices) {
                    sum[i] += (take[2 * i].toInt() and 0xFF) or (take[2 * i + 1].toInt() shl 8)
                }
            }
            val out = ByteArray(BLOCK_BYTES)
            for (i in sum.indices) {
                val sample = sum[i].coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out[2 * i] = sample.toByte()
                out[2 * i + 1] = (sample shr 8).toByte()
            }
            blocks(out)
            deadline += BLOCK_NANOS
            val wait = deadline - System.nanoTime()
            if (wait > 0) {
                LockSupport.parkNanos(wait)
            } else if (wait < -MAX_LATE_NANOS) {
                deadline = System.nanoTime() // fell far behind (a suspended machine): start the clock afresh
            }
        }
    }

    /** One source's 16-bit stereo, written as it arrives. */
    inner class Input : AutoCloseable {
        private val buffer = ByteArray(MAX_BUFFERED)
        private var start = 0
        private var size = 0
        private var playing = false

        @Synchronized
        fun write(data: ByteArray, length: Int = data.size) {
            var from = 0
            var count = length
            if (count > MAX_BUFFERED) {
                from = count - MAX_BUFFERED
                count = MAX_BUFFERED
            }
            val overflow = size + count - MAX_BUFFERED
            if (overflow > 0) {
                start = (start + overflow) % MAX_BUFFERED
                size -= overflow
            }
            for (i in 0 until count) buffer[(start + size + i) % MAX_BUFFERED] = data[from + i]
            size += count
        }

        /** Fills [into] with the next block; false while buffering. */
        @Synchronized
        fun take(into: ByteArray): Boolean {
            if (!playing && size < PRIMED) return false
            if (size < BLOCK_BYTES) {
                playing = false
                return false
            }
            playing = true
            for (i in 0 until BLOCK_BYTES) into[i] = buffer[(start + i) % MAX_BUFFERED]
            start = (start + BLOCK_BYTES) % MAX_BUFFERED
            size -= BLOCK_BYTES
            return true
        }

        override fun close() {
            synchronized(inputs) { inputs -= this }
        }
    }

    private companion object {
        const val BLOCK_NANOS = 10_000_000L
        const val MAX_LATE_NANOS = 200_000_000L
        const val PRIMED = 3 * BLOCK_BYTES
        const val MAX_BUFFERED = 20 * BLOCK_BYTES
    }
}
