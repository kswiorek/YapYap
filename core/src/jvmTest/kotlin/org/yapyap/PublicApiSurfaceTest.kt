package org.yapyap


import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * GUI boundary enforcement, core side (companion: `GuiApiBoundaryTest` in `:composeApp`).
 *
 * `:core` compiles as a single module per target, so `internal` is usable from every core
 * source set (common + platform) yet invisible to `:composeApp`. This test locks that in:
 *
 * 1. Every declaration in core's main sources carries an explicit visibility modifier
 *    (top-level and direct members; `override` members, enum entries and data-class
 *    constructor properties are exempt, matching explicit-API rules). A missing modifier
 *    fails the build — no silent `public` defaults.
 *
 *    Known gap: constructor properties of non-`data` classes are indistinguishable from
 *    `data`-class ones to this line scan, so those rely on the explicit-API compiler
 *    warnings in build output instead.
 * 2. Every `public` top-level declaration is on the whitelist below. Anything else must be
 *    `internal`. Adding a new `public` type fails until it is deliberately listed here.
 *
 * The whitelist has two tiers: GUI API (importable by `:composeApp`, see
 * `GuiApiBoundaryTest`) and shared-internal vocabulary (public only because
 * SQLDelight-generated code or a public signature references it — never imported by the GUI).
 */
class PublicApiSurfaceTest {

    private val publicTopLevelWhitelist: Set<String> = setOf(
        // --- GUI API: orchestrator entry points -------------------------------------
        "org.yapyap.orchestrator.Orchestrator",
        "org.yapyap.wiring.OrchestratorFactory",
        "org.yapyap.orchestrator.OrchestratorState",
        "org.yapyap.routing.router.LocalTransportStatus",
        "org.yapyap.routing.router.DirectLinkStatus",
        "org.yapyap.routing.router.NodeActivity",
        "org.yapyap.routing.router.RelayStatus",
        "org.yapyap.routing.router.TransportProblem",
        "org.yapyap.routing.router.TransportProblemKind",
        "org.yapyap.routing.router.RecoveryAction",
        "org.yapyap.orchestrator.BootProgress",
        "org.yapyap.orchestrator.BootPhase",
        "org.yapyap.orchestrator.NodeMode",
        "org.yapyap.orchestrator.SetupIntent",
        "org.yapyap.orchestrator.SetupResult",
        "org.yapyap.orchestrator.BootstrapEndpoint",
        "org.yapyap.wiring.LoopbackTransport",
        "org.yapyap.orchestrator.runtime.OrchestratorRuntime",
        "org.yapyap.orchestrator.runtime.Outcome",
        "org.yapyap.orchestrator.runtime.CreateResult",
        "org.yapyap.orchestrator.runtime.account.AccountService",
        "org.yapyap.orchestrator.runtime.admin.AdminService",
        "org.yapyap.orchestrator.runtime.config.ConfigService",
        "org.yapyap.orchestrator.runtime.identity.IdentityService",
        "org.yapyap.orchestrator.runtime.identity.AccountView",
        "org.yapyap.orchestrator.runtime.identity.DeviceView",
        "org.yapyap.orchestrator.runtime.identity.AccountAvailability",
        "org.yapyap.orchestrator.runtime.identity.AvailabilityLabel",
        "org.yapyap.orchestrator.runtime.identity.AccountProfile",
        "org.yapyap.orchestrator.runtime.identity.ProfileImage",
        "org.yapyap.orchestrator.runtime.account.ProfileUpdate",
        "org.yapyap.orchestrator.runtime.account.ProfileImageChange",
        "org.yapyap.orchestrator.runtime.account.ImageRefusal",
        "org.yapyap.orchestrator.runtime.account.ProfileUpdateRefusal",
        "org.yapyap.orchestrator.runtime.message.MessagingService",
        "org.yapyap.orchestrator.runtime.message.MessageDisplayItem",
        "org.yapyap.orchestrator.runtime.message.MessageEvent",
        "org.yapyap.orchestrator.runtime.message.RoomPreview",
        "org.yapyap.orchestrator.runtime.message.RoomMessageWindow",
        "org.yapyap.orchestrator.runtime.message.SendMessageResult",
        "org.yapyap.orchestrator.runtime.message.Message",
        "org.yapyap.orchestrator.runtime.message.OutgoingSend",
        "org.yapyap.orchestrator.runtime.message.OutgoingFile",
        "org.yapyap.orchestrator.runtime.message.OutgoingSendState",
        "org.yapyap.orchestrator.runtime.message.SendRefusal",
        "org.yapyap.orchestrator.runtime.message.ReactionSummary",
        "org.yapyap.orchestrator.runtime.message.FanoutReport",
        "org.yapyap.orchestrator.runtime.message.MessageDelivery",
        "org.yapyap.orchestrator.runtime.room.RoomService",
        "org.yapyap.orchestrator.runtime.room.RoomDetails",
        "org.yapyap.orchestrator.runtime.room.RoomMemberView",
        "org.yapyap.orchestrator.runtime.room.CreateRoomRefusal",
        "org.yapyap.orchestrator.runtime.room.RoomEventRefusal",
        "org.yapyap.orchestrator.runtime.friend.FriendService",
        "org.yapyap.orchestrator.runtime.friend.Relations",
        "org.yapyap.orchestrator.runtime.friend.FriendRefusal",
        "org.yapyap.orchestrator.runtime.settings.AccountSettingsService",
        "org.yapyap.orchestrator.runtime.settings.AccountSettings",
        "org.yapyap.orchestrator.runtime.settings.AccountSettingsRefusal",
        "org.yapyap.protocol.SpaceRailEntry",
        "org.yapyap.orchestrator.runtime.space.SpaceService",
        "org.yapyap.orchestrator.runtime.space.SpaceDetails",
        "org.yapyap.orchestrator.runtime.space.SpaceMemberView",
        "org.yapyap.orchestrator.runtime.space.SpaceRoleView",
        "org.yapyap.orchestrator.runtime.space.SpaceRoomView",
        "org.yapyap.orchestrator.runtime.space.SpaceOfferView",
        "org.yapyap.orchestrator.runtime.space.SpaceEventRefusal",
        "org.yapyap.orchestrator.runtime.space.SpaceMediaKeys",
        "org.yapyap.orchestrator.runtime.call.CallService",
        "org.yapyap.orchestrator.runtime.call.RoomCall",
        "org.yapyap.orchestrator.runtime.call.CallParticipant",
        "org.yapyap.orchestrator.runtime.call.CurrentCall",
        "org.yapyap.orchestrator.runtime.call.RingOut",
        "org.yapyap.orchestrator.runtime.call.SelfCallState",
        "org.yapyap.orchestrator.runtime.call.CallPeer",
        "org.yapyap.routing.router.PeerConnectionState",
        "org.yapyap.orchestrator.runtime.call.AudioLevels",
        "org.yapyap.protocol.envelopes.SourceKind",
        "org.yapyap.orchestrator.runtime.call.PublishRefusal",
        "org.yapyap.orchestrator.runtime.call.JoinRefusal",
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
        "org.yapyap.orchestrator.runtime.onboarding.OnboardingService",
        "org.yapyap.orchestrator.runtime.onboarding.InspectInviteResult",
        "org.yapyap.orchestrator.runtime.onboarding.SponsorOutcome",
        "org.yapyap.orchestrator.runtime.onboarding.SponsorRefusal",
        "org.yapyap.orchestrator.runtime.onboarding.InviteDefect",
        "org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal",
        "org.yapyap.orchestrator.runtime.push.PushService",
        "org.yapyap.orchestrator.runtime.push.PushGatewayView",
        "org.yapyap.orchestrator.runtime.push.LocalPushTargetView",
        "org.yapyap.orchestrator.runtime.push.AlertTargetRefusal",
        "org.yapyap.orchestrator.runtime.hosting.HostingService",
        "org.yapyap.orchestrator.runtime.hosting.HostedServicesView",
        "org.yapyap.orchestrator.runtime.hosting.HostedIceServer",
        "org.yapyap.orchestrator.runtime.hosting.HostingRefusal",
        "org.yapyap.routing.router.PushGatewayFailure",
        "org.yapyap.routing.router.PushGatewayStats",
        "org.yapyap.orchestrator.runtime.file.FileTransferService",
        "org.yapyap.orchestrator.runtime.file.FileState",
        "org.yapyap.orchestrator.runtime.file.StoredFile",
        "org.yapyap.orchestrator.runtime.file.FileOrigin",
        "org.yapyap.protocol.envelopes.MessageAttachment",
        "org.yapyap.protocol.envelopes.WireExtension",
        "org.yapyap.protocol.envelopes.MediaSize",
        "org.yapyap.protocol.envelopes.FcmClientConfig",
        "org.yapyap.protocol.envelopes.PushWakeUrgency",
        "org.yapyap.transport.push.PushWakeMarker",
        "org.yapyap.orchestrator.runtime.message.ThreadSummary",
        "org.yapyap.orchestrator.runtime.message.ReadPosition",
        "org.yapyap.orchestrator.runtime.message.RoomUnread",
        "org.yapyap.orchestrator.runtime.message.UnreadMessages",
        "org.yapyap.orchestrator.runtime.message.MessageSearchHit",
        "org.yapyap.orchestrator.runtime.message.MessageSearchPage",
        "org.yapyap.orchestrator.runtime.message.SearchCursor",
        "org.yapyap.orchestrator.runtime.message.SearchTerms",
        "org.yapyap.orchestrator.file.FileSource",
        "org.yapyap.orchestrator.file.FileStorage",
        "org.yapyap.orchestrator.runtime.message.PickedFile",
        "org.yapyap.orchestrator.DeviceUse",
        "org.yapyap.orchestrator.OnboardingState",
        "org.yapyap.orchestrator.ResetReason",
        // --- GUI API: shared vocabulary ----------------------------------------------
        "org.yapyap.protocol.PeerId",
        "org.yapyap.protocol.RoomId",
        "org.yapyap.protocol.SpaceId",
        "org.yapyap.protocol.RoleId",
        "org.yapyap.protocol.JoinPolicy",
        "org.yapyap.protocol.AccessBit",
        "org.yapyap.protocol.MessageId",
        "org.yapyap.protocol.Base64Url",
        "org.yapyap.protocol.TorEndpoint",
        "org.yapyap.protocol.AccountId",
        "org.yapyap.protocol.DeviceType",
        "org.yapyap.protocol.RoomType",
        "org.yapyap.protocol.envelopes.CallChange",
        "org.yapyap.protocol.envelopes.MarkOp",
        "org.yapyap.protocol.RoomMemberRole",
        "org.yapyap.protocol.RoomMemberStatus",
        "org.yapyap.protocol.AccountRole",
        "org.yapyap.protocol.IdentityStatus",
        "org.yapyap.protocol.FileId",
        "org.yapyap.protocol.LocalSourceId",
        "org.yapyap.protocol.RemoteStreamId",
        "org.yapyap.config.Setting",
        "org.yapyap.config.ConfigValue",
        "org.yapyap.config.UpdateResult",
        "org.yapyap.config.NumberSetting",
        "org.yapyap.config.NumberUnit",
        "org.yapyap.config.TextSetting",
        "org.yapyap.config.ToggleSetting",
        "org.yapyap.config.ChoiceSetting",
        "org.yapyap.config.ChoiceOption",
        "org.yapyap.config.SettingGroups",
        "org.yapyap.config.PeriodSetting",
        "org.yapyap.config.NetworkPolicyStatus",
        "org.yapyap.config.AvailableUpdate",
        "org.yapyap.config.ReleaseAsset",
        "org.yapyap.config.NetworkPolicyProblem",
        // --- Shared-internal vocabulary (public for codegen/signatures; NOT GUI API) --
        "org.yapyap.protocol.MessagePayloadFamily",
        "org.yapyap.protocol.DagPayloadType",
        "org.yapyap.protocol.SyncPayloadType",
        "org.yapyap.protocol.envelopes.PacketNackReason",
        "org.yapyap.crypto.identity.SignedPreKeyStatus",
        "org.yapyap.crypto.store.OpkStatus",
        "org.yapyap.crypto.e2ee.session.SessionRole",
        "org.yapyap.crypto.e2ee.session.SessionStatus",
        "org.yapyap.crypto.e2ee.session.X3dhMode",
        "org.yapyap.orchestrator.dag.VerificationState",
        "org.yapyap.orchestrator.dag.DecodeState",
        "org.yapyap.orchestrator.dag.MessageAuthorization",
        "org.yapyap.protocol.TransferId",
        "org.yapyap.protocol.SyncId",
        "org.yapyap.protocol.SealKey",
        "org.yapyap.protocol.ContentId",
        "org.yapyap.orchestrator.file.FileDescriptorStatus",
        "org.yapyap.orchestrator.file.FileReceiveStatus",
        "org.yapyap.orchestrator.file.PendingFilePullStatus",
        "org.yapyap.orchestrator.metadata.MetadataSubjectKind",
        "org.yapyap.protocol.identity.PublicKey",
        "org.yapyap.protocol.identity.SigningPublicKey",
        "org.yapyap.protocol.identity.EncryptionPublicKey",
        "org.yapyap.protocol.identity.SignedPreKeyId",
        "org.yapyap.protocol.identity.OneTimePreKeyId",
    )

    private val visibilityModifiers = setOf("public", "internal", "private", "protected")

    private val declarationKeywords = setOf(
        "class", "interface", "object", "fun", "val", "var", "typealias",
        "companion", "enum", "sealed", "data", "value", "annotation",
        "abstract", "open", "expect", "actual", "const", "suspend", "inline",
        "infix", "operator", "tailrec", "external", "inner", "lateinit",
    )

    private val softKeywords = setOf(
        "expect", "actual", "sealed", "data", "value", "enum", "annotation",
        "abstract", "open", "const", "suspend", "inline", "infix", "operator",
        "tailrec", "external", "inner", "lateinit",
    )

    private val hardKeywords = setOf(
        "class", "interface", "object", "fun", "val", "var", "typealias", "companion",
    )

    /** Top-level keywords that open a member scope (for tracking the enclosing type). */
    private val typeScopeKeywords = setOf("class", "interface", "object", "enum", "annotation")

    private data class Violation(val file: String, val line: Int, val text: String, val reason: String)

    private fun coreSrcRoots(): List<File> {
        val base = if (File("src").isDirectory) File("src") else File("core/src")
        assertTrue(base.isDirectory, "Cannot locate core sources from ${File(".").absolutePath}")
        return base.listFiles()!!.filter { it.isDirectory && it.name.endsWith("Main") }
    }

    private fun topLevelName(tokens: List<String>): String? {
        var i = 0
        while (i < tokens.size && tokens[i] in softKeywords) i++
        if (i >= tokens.size || tokens[i] !in hardKeywords) return null
        if (tokens[i] == "companion") return "companion"
        if (i + 1 >= tokens.size) return null
        var j = i + 1
        // Skip generic parameter lists (`fun <T> foo`).
        while (j < tokens.size && tokens[j].startsWith("<")) j++
        if (j >= tokens.size) return null
        val raw = tokens[j].trimStart('(', '@')
        val name = raw.split('(', '<', ':', '=', ',', ' ').firstOrNull().orEmpty()
        if (!name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) return null
        return name
    }

    private fun scan(): List<Violation> {
        val violations = mutableListOf<Violation>()
        for (root in coreSrcRoots()) {
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file ->
                    var pkg = ""
                    // Explicit modifier (or "missing") of the enclosing top-level type-like
                    // declaration; null outside member scopes (e.g. inside top-level funs).
                    var currentTop: String? = null
                    val rel = root.toPath().relativize(file.toPath()).toString()
                    file.readLines().forEachIndexed { index, raw ->
                        val lineNo = index + 1
                        val indent = raw.takeWhile { it == ' ' }.length
                        val line = raw.trim().trimStart('﻿')
                        if (line.isEmpty() || line.startsWith("//") || line.startsWith("*") ||
                            line.startsWith("/*") || line.startsWith("@") ||
                            line.startsWith("}") || line.startsWith(")") ||
                            line.startsWith("import ") || line.startsWith("package ")
                        ) {
                            if (line.startsWith("package ")) pkg = line.removePrefix("package ").trim()
                            return@forEachIndexed
                        }
                        val tokens = line.split(Regex("\\s+"))
                        if (indent == 0) {
                            if (tokens[0] !in visibilityModifiers) {
                                violations += Violation(
                                    rel, lineNo, line,
                                    "top-level declaration without explicit visibility " +
                                            "(mark internal, or whitelist as public)",
                                )
                            } else if (tokens[0] == "public") {
                                val name = topLevelName(tokens.drop(1))
                                if (name == null || (name != "companion" && "$pkg.$name" !in publicTopLevelWhitelist)) {
                                    violations += Violation(
                                        rel, lineNo, line,
                                        "public top-level declaration is not on the whitelist " +
                                                "(mark internal, or deliberately list it)",
                                    )
                                }
                            }
                            // Track the enclosing scope: member checks below only apply
                            // inside public top-level types (members of internal types
                            // are exempt, matching the compiler).
                            val headAfterVis = tokens.drop(1).dropWhile { it in softKeywords }.firstOrNull()
                            currentTop = if (headAfterVis != null && headAfterVis.trimStart('(') in typeScopeKeywords) {
                                tokens[0].takeIf { it in visibilityModifiers } ?: "missing"
                            } else {
                                null
                            }
                        } else if (indent == 4) {
                            if ("override" in tokens) return@forEachIndexed
                            if (tokens[0] in visibilityModifiers) return@forEachIndexed
                            // Data-class constructor properties (`val x: T,`) carry no
                            // modifier by design; see the KDoc gap note.
                            if ((tokens[0] == "val" || tokens[0] == "var") && line.endsWith(",")) {
                                return@forEachIndexed
                            }
                            val head = tokens.dropWhile { it in softKeywords }.firstOrNull()?.trimStart('(')
                            if (head != null && head in declarationKeywords && currentTop == "public") {
                                violations += Violation(
                                    rel, lineNo, line,
                                    "member declaration without explicit visibility",
                                )
                            }
                        }
                        // Deeper indents (locals, nested-type members) are out of scope:
                        // the explicit-API compiler warnings still surface them in build output.
                    }
                }
        }
        return violations
    }

    @Test
    fun `public surface matches the whitelist`() {
        val violations = scan()
        assertTrue(
            violations.isEmpty(),
            "GUI boundary violations (${violations.size}):\n" +
                    violations.joinToString("\n") { "  ${it.file}:${it.line}: ${it.reason}\n    ${it.text}" },
        )
    }
}
