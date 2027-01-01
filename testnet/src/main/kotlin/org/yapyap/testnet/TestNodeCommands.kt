package org.yapyap.testnet

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path
import org.yapyap.media.AudioOptions
import org.yapyap.media.AutoGain
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.DeviceUse
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.SetupIntent
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.orchestrator.runtime.hosting.HostedIceServer
import org.yapyap.orchestrator.runtime.message.Message
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.OutgoingSendState
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.RoomMessageWindow
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.envelopes.FcmClientConfig
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import kotlin.io.encoding.Base64
import kotlin.uuid.ExperimentalUuidApi

/**
 * The node's commands: a name and a body of lines in, lines out. Accounts and rooms go by their names, and the direct
 * chat with an account by `@` and the account's name; with the node's own account that is its self room.
 */
internal class TestNodeCommands(private val orchestrator: Orchestrator) {
    private val windows = HashMap<RoomId, RoomMessageWindow>()
    private val windowsLock = Mutex()
    private val scope = CoroutineScope(Dispatchers.Default)

    suspend fun run(command: String, body: String): String {
        val lines = body.lines()
        return when (command) {
            "state" -> orchestrator.state.value.toString()
            "onboarding" -> orchestrator.onboardingState.value.toString()
            "transport" -> orchestrator.transportStatus.value.toString()
            "direct-links" -> orchestrator.directLinkStatus.value.toString()
            "found" -> {
                orchestrator.completeSetup(SetupIntent.Genesis(lines.single()))
                ""
            }

            "join" -> setUp(SetupIntent.NewAccountFirstDevice(lines.single()))
            "join-device" -> setUp(SetupIntent.AddDeviceToExistingAccount)
            else -> run(orchestrator.runtime(), command, lines)
        }
    }

    private suspend fun setUp(intent: SetupIntent): String =
        Base64.encode(checkNotNull(orchestrator.completeSetup(intent).inviteBytes))

    private suspend fun run(runtime: OrchestratorRuntime, command: String, lines: List<String>): String =
        when (command) {
            "sponsor" -> runtime.onboarding.sponsorNewcomer(Base64.decode(lines.single())).toString()
            "accounts" -> runtime.identity.accounts.value
                .joinToString("\n") { "${it.displayName} ${it.availability} ${it.devices.size}" }

            "befriend" -> done(runtime.friends.request(accountNamed(lines.single())))
            "friends" -> runtime.friends.relations.value.friends.joinToString("\n") { nameOf(it) }

            "create-room" -> createRoom(lines.first(), lines.drop(1).toSet())
            "rooms" -> runtime.rooms.rooms.value.joinToString("\n") { it.name }
            "send" -> send(roomNamed(lines.first()), lines.drop(1).joinToString("\n"))
            "messages" -> texts(roomNamed(lines.single())).joinToString("\n")
            "count" -> countMessages(roomNamed(lines.single())).toString()
            "unread" -> (runtime.messaging.unread.value?.let { it[roomNamed(lines.single())]?.count ?: 0 }).toString()
            "read" -> {
                runtime.messaging.markRead(roomNamed(lines.single()))
                ""
            }

            "archive" -> done(runtime.accountSettings.setRoomHidden(roomNamed(lines.single()), true))
            "unarchive" -> done(runtime.accountSettings.setRoomHidden(roomNamed(lines.single()), false))
            "mute-room" -> done(runtime.accountSettings.setRoomMuted(roomNamed(lines.single()), true))
            "archived" -> namesOf(runtime.accountSettings.settings.value?.hiddenRooms)
            "muted" -> namesOf(runtime.accountSettings.settings.value?.mutedRooms)

            "choose-status" -> done(runtime.accountSettings.setChosenStatus(ShownStatus.valueOf(lines.single())))

            "send-file" -> sendFile(roomNamed(lines[0]), Path(lines[1]))
            "files" -> shownIn(roomNamed(lines.single())).flatMap { it.attachments }.joinToString("\n") { it.fileId.value }
            "file" -> describe(runtime.files.fileState(FileId(lines.single())))
            "download" -> {
                runtime.files.downloadFile(FileId(lines.single()))
                ""
            }

            "delete-file" -> {
                runtime.files.deleteFile(FileId(lines.single()))
                ""
            }

            "active" -> setActive(runtime, lines.single().toBooleanStrict())
            "host-push" -> done(
                runtime.hosting.setPushGateway(
                    firebaseProject(lines.first()),
                    lines.drop(1).joinToString("\n")
                )
            )

            "gateways" -> runtime.push.gateways.value.orEmpty()
                .joinToString("\n") { "${it.ownerDisplayName} ${it.fcm.projectId}" }
            "wake-by-fcm" -> done(runtime.push.registerFcmTarget(projectId = lines[0], token = lines[1]))
            "wake-by-unified-push" -> registerUnifiedPush(runtime, lines.single())
            "push-target" -> runtime.push.localTarget.value.toString()
            "unwakeable" -> runtime.push.unwakeableAccounts.value.map { nameOf(it) }.joinToString("\n")

            "host-turn" -> done(runtime.hosting.setIceServer(HostedIceServer(listOf(lines[0]), lines[1], lines[2])))
            "ringing" -> runtime.calls.ringing.value.map { nameOf(it) }.joinToString("\n")
            "call" -> {
                // A steady tone, which noise suppression and the voice detector exist to keep out.
                runtime.calls.setInput(null, AudioOptions(false, false, AutoGain.OFF), VoiceGate.VoiceActivity(voice = false))
                done(runtime.calls.join(roomNamed(lines.single())))
            }

            "hang-up" -> {
                runtime.calls.leave()
                ""
            }

            "decline" -> {
                runtime.calls.decline(roomNamed(lines.single()))
                ""
            }

            "mute" -> {
                runtime.calls.setMuted(lines.single().toBooleanStrict())
                ""
            }

            "in-call" -> inCall(runtime)
            else -> error("unknown command")
        }

    /** One line per other device in our call: its account, the connection and how loud it arrives, 0 to 1. */
    private suspend fun inCall(runtime: OrchestratorRuntime): String {
        val levels = runtime.calls.audioLevels.value.peers
        return runtime.calls.current.value?.peers.orEmpty().map {
            "${nameOf(it.account)} ${it.connection} ${levels[it.device] ?: 0f}"
        }.joinToString("\n")
    }

    /**
     * Says whether the user is at this computer, and from the first time on hands over what is unread, as the app's
     * notifier does.
     */
    private fun setActive(runtime: OrchestratorRuntime, active: Boolean): String {
        runtime.reportDeviceUse(if (active) DeviceUse.IN_USE else DeviceUse.IDLE)
        if (!alerting) {
            alerting = true
            scope.launch {
                runtime.messaging.unread.filterNotNull().collect { rooms ->
                    for (room in rooms.keys) {
                        runtime.push.handOver(
                            room,
                            runtime.messaging.unreadMessages(room).messages.map { it.messageId })
                    }
                }
            }
        }
        return ""
    }

    private var alerting = false

    private fun firebaseProject(projectId: String) =
        FcmClientConfig(projectId, applicationId = "1:1:android:testnet", apiKey = "testnet", gcmSenderId = "1")

    /** Registers [endpoint] with keys as a UnifiedPush app on a phone makes them. */
    private suspend fun registerUnifiedPush(runtime: OrchestratorRuntime, endpoint: String): String {
        val generator = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val point = (generator.generateKeyPair().public as ECPublicKey).w
        val coordinates = listOf(point.affineX, point.affineY).map { number ->
            val bytes = number.toByteArray().takeLast(COORDINATE_BYTES)
            ByteArray(COORDINATE_BYTES - bytes.size) + bytes
        }
        val publicKey = byteArrayOf(UNCOMPRESSED_POINT) + coordinates[0] + coordinates[1]
        val authSecret = ByteArray(AUTH_SECRET_BYTES).also { SecureRandom().nextBytes(it) }
        return done(runtime.push.registerUnifiedPushTarget(endpoint, publicKey, authSecret))
    }

    private suspend fun createRoom(name: String, memberNames: Set<String>): String {
        val result = orchestrator.runtime().rooms.createRoom(name, memberNames.map { accountNamed(it) }.toSet())
        check(result is CreateResult.Created) { "$result" }
        return ""
    }

    private fun accountNamed(name: String): AccountId =
        checkNotNull(orchestrator.runtime().identity.accounts.value.firstOrNull { it.displayName == name }) { "no account $name" }
            .accountId

    private fun nameOf(account: AccountId): String =
        orchestrator.runtime().identity.accounts.value.first { it.accountId == account }.displayName

    private suspend fun roomNamed(name: String): RoomId {
        val rooms = orchestrator.runtime().rooms
        if (name.startsWith("@")) {
            val account = accountNamed(name.drop(1))
            return rooms.directRoom(account)
                ?: checkNotNull(rooms.rooms.value.firstOrNull { it.type == RoomType.SELF }) { "no self room" }.roomId
        }
        return checkNotNull(rooms.rooms.value.firstOrNull { it.name == name }) { "no room $name" }.roomId
    }

    private suspend fun nameOf(room: RoomId): String {
        val runtime = orchestrator.runtime()
        val directWith = runtime.identity.accounts.value.firstOrNull { runtime.rooms.directRoom(it.accountId) == room }
        return directWith?.let { "@${it.displayName}" } ?: runtime.rooms.rooms.value.first { it.roomId == room }.name
    }

    /** The names of those of [rooms] that this device has. */
    private suspend fun namesOf(rooms: Set<RoomId>?): String {
        val held = orchestrator.runtime().rooms.rooms.value.map { it.roomId }.toSet()
        return rooms.orEmpty().filter { it in held }.map { nameOf(it) }.sorted().joinToString("\n")
    }

    private suspend fun send(room: RoomId, text: String): String {
        val result = orchestrator.runtime().messaging.sendMessage(room, Message(text))
        check(result is SendMessageResult.Sent) { "$result" }
        return result.toString()
    }

    /** Sends the file at [path] without keeping a copy of it, and returns its id once the message is out. */
    @OptIn(ExperimentalUuidApi::class)
    private suspend fun sendFile(room: RoomId, path: Path): String {
        val messaging = orchestrator.runtime().messaging
        val file = PickedFile(path.name, mimeType = null, FileSource.LocalPath(path), keepCopy = false)
        val result = messaging.sendMessage(room, Message("", listOf(file)))
        check(result is SendMessageResult.Preparing) { "$result" }
        val outcome = messaging.outgoingSends.mapNotNull { it[result.sendId]?.state }
            .first { it != OutgoingSendState.Preparing }
        messaging.acknowledgeSend(result.sendId)
        check(outcome is OutgoingSendState.Sent) { "$outcome" }
        val message = messaging.getMessage(outcome.messageId) as MessageDisplayItem.Text
        return message.attachments.single().fileId.value
    }

    /** The state's name, and after it the file's place, or the bytes that are here. */
    private fun describe(state: FileState): String = when (state) {
        is FileState.Available -> "Available ${state.source.location}"
        is FileState.Receiving -> "${if (state.stalled) "Stalled" else "Receiving"} ${state.receivedBytes}"
        is FileState.Requesting -> if (state.unavailable) "Unavailable" else "Requesting"
        FileState.NotDownloaded -> "NotDownloaded"
        FileState.NoSpace -> "NoSpace"
        FileState.Failed -> "Failed"
    }

    private suspend fun texts(room: RoomId): List<String> = shownIn(room).map { it.text }

    /** What the open window of [room] shows; it fills on its own after the first call, as in the app. */
    private suspend fun shownIn(room: RoomId): List<MessageDisplayItem.Text> {
        val window = windowsLock.withLock { windows.getOrPut(room) { orchestrator.runtime().messaging.openRoom(room) } }
        return window.displayItems.value.filterIsInstance<MessageDisplayItem.Text>()
    }

    /** How many messages the device can show in [room], from the newest one back; as [shownIn], complete from the second call on. */
    private suspend fun countMessages(room: RoomId): Int {
        shownIn(room)
        val window = windowsLock.withLock { windows.getValue(room) }
        while (window.loadOlder() > 0) Unit
        return shownIn(room).size
    }

    private fun done(outcome: Outcome<*>): String {
        check(outcome !is Outcome.Refused) { "$outcome" }
        return ""
    }

    private companion object {
        const val COORDINATE_BYTES = 32
        const val UNCOMPRESSED_POINT: Byte = 4
        const val AUTH_SECRET_BYTES = 16
    }
}
