package org.yapyap

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * GUI boundary enforcement, consumer side (companion: `PublicApiSurfaceTest` in `:core`).
 *
 * The PoC GUI in `:composeApp` may only use the orchestrator entry points, the runtime
 * services, and the shared vocabulary — every interaction goes through
 * `Orchestrator.runtime()`. Any other `org.yapyap.*` import fails this test: that is a
 * missing runtime API, not a license to bypass (ask, don't import).
 *
 * Allowed imports:
 * - `org.yapyap.orchestrator.runtime.*` (the whole subtree is GUI API by design),
 * - the entry points: `OrchestratorFactory` and `LoopbackTransport` in `wiring`, and types
 *   in the `org.yapyap.orchestrator` root package (exact list below; never its sub-packages),
 * - the shared vocabulary types (exact list below),
 * - `:composeApp`'s own code (`org.yapyap.*` outside the core packages above).
 *
 * The scan covers `:androidApp` and `:headless` too: the Android app around the GUI and the headless relay are
 * held to the same boundary.
 */
class GuiApiBoundaryTest {

    private val allowedExactImports: Set<String> = setOf(
        "org.yapyap.orchestrator.Orchestrator",
        "org.yapyap.wiring.OrchestratorFactory",
        "org.yapyap.wiring.LoopbackTransport",
        "org.yapyap.orchestrator.OrchestratorState",
        "org.yapyap.routing.router.LocalTransportStatus",
        "org.yapyap.routing.router.DirectLinkStatus",
        "org.yapyap.routing.router.NodeActivity",
        "org.yapyap.routing.router.RelayStatus",
        "org.yapyap.routing.router.TransportProblem",
        "org.yapyap.routing.router.TransportProblemKind",
        "org.yapyap.routing.router.RecoveryAction",
        "org.yapyap.routing.router.PeerConnectionState",
        "org.yapyap.routing.router.PushGatewayFailure",
        "org.yapyap.routing.router.PushGatewayStats",
        "org.yapyap.protocol.envelopes.SourceKind",
        "org.yapyap.protocol.envelopes.MediaSize",
        "org.yapyap.protocol.envelopes.MessageAttachment",
        "org.yapyap.protocol.envelopes.FcmClientConfig",
        "org.yapyap.orchestrator.BootProgress",
        "org.yapyap.orchestrator.BootPhase",
        "org.yapyap.orchestrator.NodeMode",
        "org.yapyap.orchestrator.SetupIntent",
        "org.yapyap.orchestrator.SetupResult",
        "org.yapyap.orchestrator.BootstrapEndpoint",
        "org.yapyap.orchestrator.DeviceUse",
        "org.yapyap.orchestrator.OnboardingState",
        "org.yapyap.orchestrator.ResetReason",
        "org.yapyap.protocol.PeerId",
        "org.yapyap.protocol.RoomId",
        "org.yapyap.protocol.SpaceId",
        "org.yapyap.protocol.SpaceRailEntry",
        "org.yapyap.protocol.RoleId",
        "org.yapyap.protocol.JoinPolicy",
        "org.yapyap.protocol.ShownStatus",
        "org.yapyap.protocol.AccessBit",
        "org.yapyap.protocol.MessageId",
        "org.yapyap.protocol.Base64Url",
        "org.yapyap.protocol.TorEndpoint",
        "org.yapyap.protocol.AccountId",
        "org.yapyap.protocol.DeviceType",
        "org.yapyap.protocol.RoomType",
        "org.yapyap.protocol.envelopes.CallChange",
        "org.yapyap.protocol.RoomMemberRole",
        "org.yapyap.protocol.RoomMemberStatus",
        "org.yapyap.protocol.AccountRole",
        "org.yapyap.protocol.IdentityStatus",
        "org.yapyap.protocol.FileId",
        "org.yapyap.protocol.LocalSourceId",
        "org.yapyap.protocol.RemoteStreamId",
        "org.yapyap.media.Media",
        "org.yapyap.media.MediaDevice",
        "org.yapyap.media.MediaDeviceId",
        "org.yapyap.media.MediaDeviceKind",
        "org.yapyap.media.AudioRoute",
        "org.yapyap.media.CameraFacing",
        "org.yapyap.media.CallAudioRouter",
        "org.yapyap.media.CallOutput",
        "org.yapyap.media.ScreenCaptureAccess",
        "org.yapyap.media.AudioOptions",
        "org.yapyap.media.AutoGain",
        "org.yapyap.media.MicTest",
        "org.yapyap.media.VoiceGate",
        "org.yapyap.media.VideoFormat",
        "org.yapyap.media.VideoContent",
        "org.yapyap.protocol.envelopes.VideoLimit",
        "org.yapyap.media.VideoCodec",
        "org.yapyap.protocol.envelopes.Bitrate",
        "org.yapyap.media.VideoSettings",
        "org.yapyap.media.OpenResult",
        "org.yapyap.media.VideoFrame",
        "org.yapyap.media.VideoSubscription",
        "org.yapyap.media.AudioApp",
        "org.yapyap.media.AudioAppId",
        "org.yapyap.media.DesktopAudio",
        "org.yapyap.orchestrator.file.FileSource",
        "org.yapyap.orchestrator.file.FileStorage",
        "org.yapyap.config.Setting",
        "org.yapyap.config.ConfigValue",
        "org.yapyap.config.UpdateResult",
        "org.yapyap.config.NumberSetting",
        "org.yapyap.config.NumberUnit",
        "org.yapyap.config.TextSetting",
        "org.yapyap.config.ToggleSetting",
        "org.yapyap.config.ChoiceSetting",
        "org.yapyap.config.SettingGroups",
        "org.yapyap.config.PeriodSetting",
        "org.yapyap.config.NetworkPolicyStatus",
        "org.yapyap.config.AvailableUpdate",
        "org.yapyap.config.ReleaseAsset",
        "org.yapyap.config.UpdateCheck",
        "org.yapyap.config.NetworkPolicyProblem",
    )

    private val allowedSubtrees: Set<String> = setOf(
        "org.yapyap.orchestrator.runtime.",
    )

    /** Core packages the GUI must never import (outside the allow-lists above). */
    private val corePackages = setOf(
        "config", "crypto", "logging", "media", "orchestrator",
        "persistence", "protection", "protocol", "routing", "transport",
    )

    /** Every Kotlin file of the GUI, keyed by its path from the repository root. */
    private fun guiSources(): List<Pair<String, File>> {
        val root = if (File("composeApp").isDirectory) File(".") else File("..")
        return listOf("composeApp/src", "androidApp/src", "headless/src").flatMap { dir ->
            val base = File(root, dir)
            assertTrue(base.isDirectory, "Cannot locate $dir from ${File(".").absolutePath}")
            base.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .map { "$dir/${base.toPath().relativize(it.toPath())}" to it }
                .toList()
        }
    }

    @Test
    fun `GUI uses no star imports for core packages`() {
        // Star imports can't be verified against the allow-list (a star could
        // smuggle anything), so they are forbidden outright — use explicit
        // imports. This also guards against the IDE's Optimize Imports
        // collapsing explicit imports into `.*` (see .editorconfig: star-import
        // thresholds are disabled repo-wide, but a manual star still fails here
        // with this message instead of the generic one below).
        val stars = mutableListOf<String>()
        guiSources().forEach { (rel, file) ->
            file.readLines().forEachIndexed { index, raw ->
                val line = raw.trim()
                if (!line.startsWith("import org.yapyap.") || !line.endsWith(".*")) return@forEachIndexed
                val secondSegment = line.removePrefix("import org.yapyap.").substringBefore('.')
                if (secondSegment in corePackages) stars += "$rel:${index + 1}: $line"
            }
        }
        assertTrue(
            stars.isEmpty(),
            "Star imports of core packages are forbidden in the GUI " +
                    "(${stars.size}) — replace with explicit imports:\n" +
                    stars.joinToString("\n") { "  $it" },
        )
    }

    @Test
    fun `GUI only imports the orchestrator API`() {
        val offenders = mutableListOf<String>()
        guiSources().forEach { (rel, file) ->
            file.readLines().forEachIndexed { index, raw ->
                val line = raw.trim()
                if (!line.startsWith("import org.yapyap.")) return@forEachIndexed
                val fqn = line.removePrefix("import ").substringBefore(" as ").trim()
                if (fqn in allowedExactImports) return@forEachIndexed
                if (allowedSubtrees.any { fqn.startsWith(it) }) return@forEachIndexed
                if (fqn.endsWith(".*")) return@forEachIndexed // owned by the star-import test above
                val secondSegment = fqn.removePrefix("org.yapyap.").substringBefore('.')
                if (secondSegment !in corePackages) return@forEachIndexed // own app code
                offenders += "$rel:${index + 1}: $line"
            }
        }
        assertTrue(
            offenders.isEmpty(),
            "GUI imports outside the orchestrator API (${offenders.size}) — " +
                    "this is a missing runtime API, not a license to bypass:\n" +
                    offenders.joinToString("\n") { "  $it" },
        )
    }
}
