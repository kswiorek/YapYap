package org.yapyap.testnet

import kotlinx.coroutines.delay
import org.yapyap.media.OpenResult
import org.yapyap.media.VideoContent
import org.yapyap.media.VideoFormat
import org.yapyap.media.VideoSettings
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.envelopes.Bitrate
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.SourceKind
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import org.yapyap.protocol.envelopes.VideoLimit

/**
 * The node's commands for shared screens, run as [TestNodeCommands] are. A limit is a number, or `none`; a size goes by its height, at 16:9.
 * They are a file of their own because a node of an older version has other ones (testnet/older).
 */
internal class VideoCommands(private val orchestrator: Orchestrator) {

    /** Runs [command] and returns its answer; null when it is none of these. */
    suspend fun run(command: String, lines: List<String>): String? {
        if (command !in NAMES) return null
        val runtime = orchestrator.runtime()
        val calls = runtime.calls
        when (command) {
            "share" -> share(runtime, height = lines[0], frameRate = lines[1], content = lines[2])
            "unshare" -> calls.unpublish(SourceKind.SCREEN)
            "stand-still" -> if (lines.single() == "true") MovingScreen.stop() else MovingScreen.show(wild = false)
            "sharing" -> return calls.current.value?.let { calls.calls.value[it.roomId] }?.participants.orEmpty()
                .filter { it.streaming }
                .joinToString("\n") { sharer -> accounts().first { it.accountId == sharer.account }.displayName }

            "watch" -> calls.watch(accountNamed(lines.single()), SourceKind.SCREEN)
            "stop-watching" -> calls.stopWatching(accountNamed(lines.single()), SourceKind.SCREEN)
            "receive-limit" -> limitReceiving(runtime, height = lines[0], frameRate = lines[1], kilobits = lines[2])
            "send-limit" -> runtime.media.setVideoSettings(VideoSettings(uploadBudget = bitrate(lines.single())))
            "voice-limit" -> runtime.media.setVoiceLimit(bitrate(lines.single()))
            "picture" -> return picture(runtime, accountNamed(lines.single()))
        }
        return ""
    }

    private fun accounts() = orchestrator.runtime().identity.accounts.value

    private fun accountNamed(name: String): AccountId = accounts().first { it.displayName == name }.accountId

    /** Shares the container's screen, on which everything moves for MOTION and little for DETAIL. */
    private suspend fun share(runtime: OrchestratorRuntime, height: String, frameRate: String, content: String) {
        MovingScreen.show(wild = content == "MOTION")
        val screen = runtime.media.listScreens().first()
        val opened = runtime.media.open(screen.id, VideoFormat(size(height), frameRate.toInt()), VideoContent.valueOf(content))
        check(opened is OpenResult.Opened) { "$opened" }
        val outcome = runtime.calls.publish(SourceKind.SCREEN, opened.source)
        check(outcome !is Outcome.Refused) { "$outcome" }
    }

    private suspend fun limitReceiving(runtime: OrchestratorRuntime, height: String, frameRate: String, kilobits: String) {
        runtime.calls.setReceiveLimit(VideoLimit(size(height), number(frameRate), bitrate(kilobits)))
    }

    /** The size of [account]'s shared screen as it arrives and its frames a second; empty while none arrives. */
    private suspend fun picture(runtime: OrchestratorRuntime, account: AccountId): String {
        val stream = runtime.calls.current.value?.peers.orEmpty()
            .firstOrNull { it.account == account }?.streams?.get(SourceKind.SCREEN) ?: return ""
        val frames = AtomicInteger()
        var size = ""
        val start = TimeSource.Monotonic.markNow()
        val shown = runtime.media.showVideo(stream) { frame ->
            size = "${frame.width}x${frame.height}"
            frames.incrementAndGet()
        } ?: return ""
        delay(MEASURED)
        shown.close()
        // One frame alone is the copy of the last picture that a view starts with (KeptPicture).
        return if (frames.get() <= 1) "" else "$size ${frames.get() / (start.elapsedNow() / 1.seconds)}"
    }

    /** Even, as the app's sizes are: 480 is 854 by 480. */
    private fun size(height: String): MediaSize? = number(height)?.let { MediaSize((it * 16 / 9 + 1) / 2 * 2, it) }

    private fun bitrate(kilobits: String): Bitrate? = number(kilobits)?.let { Bitrate(it * 1_000L) }

    private fun number(limit: String): Int? = if (limit == "none") null else limit.toInt()

    private companion object {
        val NAMES =
            setOf(
                "share", "unshare", "stand-still", "sharing", "watch", "stop-watching", "receive-limit", "send-limit",
                "voice-limit", "picture",
            )

        /** Long enough to see a video of one frame a second. */
        val MEASURED = 4.seconds
    }
}
