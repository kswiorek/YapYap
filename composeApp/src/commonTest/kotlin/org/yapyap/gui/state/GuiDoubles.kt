package org.yapyap.gui.state

import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.yapyap.config.AvailableUpdate
import org.yapyap.config.UpdateCheck
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.NotificationContent
import org.yapyap.gui.session.NotificationKind
import org.yapyap.gui.session.NotificationSink
import org.yapyap.gui.session.NotificationSound
import org.yapyap.media.Media
import org.yapyap.orchestrator.DeviceUse
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.account.AccountService
import org.yapyap.orchestrator.runtime.account.ProfileUpdate
import org.yapyap.orchestrator.runtime.account.ProfileUpdateRefusal
import org.yapyap.orchestrator.runtime.admin.AdminService
import org.yapyap.orchestrator.runtime.call.CallService
import org.yapyap.orchestrator.runtime.config.ConfigService
import org.yapyap.orchestrator.runtime.file.FileTransferService
import org.yapyap.orchestrator.runtime.friend.FriendService
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.hosting.HostingService
import org.yapyap.orchestrator.runtime.identity.AccountProfile
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.IdentityService
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.onboarding.OnboardingService
import org.yapyap.orchestrator.runtime.push.PushService
import org.yapyap.orchestrator.runtime.room.RoomService
import org.yapyap.orchestrator.runtime.settings.AccountSettingsService
import org.yapyap.orchestrator.runtime.space.SpaceService
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.routing.router.NodeActivity

private const val UNUSED = "not used by this test"

/** Preferences kept in memory only. */
fun memoryPrefs(scope: CoroutineScope) = UiPreferencesController(scope, { null }, {}, {})

/**
 * Waits for [signal] in real time. Only for what follows a text: Compose string resources are loaded off the test
 * dispatcher, so virtual time cannot reach them. Everything else needs no more than `runCurrent`.
 */
suspend fun <T> awaitSignal(signal: suspend () -> T): T =
    withContext(Dispatchers.Default) { withTimeout(30.seconds) { signal() } }

/** The texts a controller showed through its error callback, in order. */
class ShownTexts : (String) -> Unit {
    private val shown = mutableListOf<String>()
    private val arrivals = Channel<String>(Channel.UNLIMITED)
    val all: List<String> get() = shown

    override fun invoke(text: String) {
        shown += text
        arrivals.trySend(text)
    }

    /** Waits for the next one. */
    suspend fun next(): String = awaitSignal { arrivals.receive() }
}

/** A child of the test's background scope that can be cancelled or inspected on its own. */
fun TestScope.childScope(): CoroutineScope =
    CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))

/**
 * Runs [action] and checks that every coroutine it started on [scope] has ended without leaving the test dispatcher:
 * no text was loaded, so none can be shown later.
 */
fun TestScope.assertEndsAtOnce(scope: CoroutineScope, action: () -> Unit) {
    val job = scope.coroutineContext.job
    val before = job.children.toSet()
    action()
    runCurrent()
    assertTrue((job.children.toSet() - before).none { it.isActive }, "still running: it waits for something")
}

/** Records the notifications of one [kind] raised and taken back; any other kind fails. */
class RecordingNotificationSink(private val kind: NotificationKind) : NotificationSink {
    data class Notified(val roomId: RoomId, val content: NotificationContent)

    /** Every notification, in order. */
    val shown = mutableListOf<Notified>()

    /** The same, to wait for the next one. */
    val next = Channel<Notified>(Channel.UNLIMITED)
    val cleared = mutableListOf<RoomId>()

    override fun notify(kind: NotificationKind, roomId: RoomId, content: NotificationContent) {
        assertEquals(this.kind, kind)
        val notified = Notified(roomId, content)
        shown += notified
        next.trySend(notified)
    }

    override fun clear(kind: NotificationKind, roomId: RoomId) {
        assertEquals(this.kind, kind)
        cleared += roomId
    }
}

class RecordingNotificationSound : NotificationSound {
    var plays = 0
        private set

    override fun play() {
        plays++
    }
}

/**
 * Serves [accounts], of which the local one is [localAccount], and [profiles], counting reads per account; [change]
 * announces a changed profile.
 */
class FakeIdentityService(accounts: List<AccountView> = emptyList()) : IdentityService {
    override val accounts = MutableStateFlow(accounts)
    override val localAccount: StateFlow<AccountView?> = MutableStateFlow(accounts.firstOrNull { it.isLocal })
    val profiles = mutableMapOf<AccountId, AccountProfile>()
    val reads = mutableMapOf<AccountId, Int>()
    private val changes = MutableSharedFlow<AccountId>(extraBufferCapacity = Int.MAX_VALUE)
    override val profileChanges: SharedFlow<AccountId> = changes

    fun change(id: AccountId, profile: AccountProfile) {
        profiles[id] = profile
        changes.tryEmit(id)
    }

    override suspend fun account(accountId: AccountId): AccountView? =
        accounts.value.firstOrNull { it.accountId == accountId }

    override suspend fun profile(accountId: AccountId): AccountProfile? {
        reads[accountId] = (reads[accountId] ?: 0) + 1
        return profiles[accountId]
    }
}

/** Records every [ProfileUpdate] and answers with [result]. */
class RecordingAccountService : AccountService {
    val updates = mutableListOf<ProfileUpdate>()
    var result: Outcome<ProfileUpdateRefusal> = Outcome.Published

    override suspend fun updateProfile(update: ProfileUpdate): Outcome<ProfileUpdateRefusal> {
        updates += update
        return result
    }

    override suspend fun removeOwnDevice(deviceId: PeerId, recoveryKey: String?): Outcome<GlobalEventRefusal> =
        error(UNUSED)

    override suspend fun removeThisDevice(recoveryKey: String?): Outcome<GlobalEventRefusal> = error(UNUSED)
    override suspend fun removeOwnAccount(successor: AccountId?): Outcome<GlobalEventRefusal> = error(UNUSED)
    override suspend fun devicesAddedBy(deviceId: PeerId): List<PeerId> = error(UNUSED)
}

/** An ordinary member's view of the network; nothing can be changed through it. */
class FakeAdminService : AdminService {
    override val localIsAdmin = MutableStateFlow(false)
    override val networkPolicyUrl = MutableStateFlow("")
    override suspend fun grantAdmin(target: AccountId) = error(UNUSED)
    override suspend fun revokeAdmin(target: AccountId) = error(UNUSED)
    override suspend fun removeAccount(target: AccountId) = error(UNUSED)
    override suspend fun removeDevice(target: PeerId) = error(UNUSED)
    override suspend fun setNetworkPolicyUrl(url: String) = error(UNUSED)
}

/** A runtime of the services a test gives it; touching any other fails. */
class FakeOrchestratorRuntime(
    messaging: MessagingService? = null,
    identity: IdentityService? = null,
    rooms: RoomService? = null,
    spaces: SpaceService? = null,
    friends: FriendService? = null,
    accountSettings: AccountSettingsService? = null,
    activity: StateFlow<NodeActivity>? = null,
    config: ConfigService? = null,
    admin: AdminService? = null,
    media: Media? = null,
) : OrchestratorRuntime {
    private val givenMessaging = messaging
    private val givenIdentity = identity
    private val givenRooms = rooms
    private val givenSpaces = spaces
    private val givenFriends = friends
    private val givenAccountSettings = accountSettings
    private val givenActivity = activity
    private val givenConfig = config
    private val givenAdmin = admin
    private val givenMedia = media

    override val messaging: MessagingService get() = givenMessaging ?: error(UNUSED)
    override val identity: IdentityService get() = givenIdentity ?: error(UNUSED)
    override val rooms: RoomService get() = givenRooms ?: error(UNUSED)
    override val spaces: SpaceService get() = givenSpaces ?: error(UNUSED)
    override val friends: FriendService get() = givenFriends ?: error(UNUSED)
    override val accountSettings: AccountSettingsService get() = givenAccountSettings ?: error(UNUSED)
    override val config: ConfigService get() = givenConfig ?: error(UNUSED)
    override val onboarding: OnboardingService get() = error(UNUSED)
    override val files: FileTransferService get() = error(UNUSED)
    override val admin: AdminService get() = givenAdmin ?: error(UNUSED)
    override val account: AccountService get() = error(UNUSED)
    override val calls: CallService get() = error(UNUSED)
    override val media: Media get() = givenMedia ?: error(UNUSED)
    override val push: PushService get() = error(UNUSED)
    override val hosting: HostingService get() = error(UNUSED)
    override val version: String get() = "1.2.3"
    override val updates: StateFlow<AvailableUpdate?> get() = error(UNUSED)
    override suspend fun checkForUpdates(): UpdateCheck = error(UNUSED)
    override val activity: StateFlow<NodeActivity> get() = givenActivity ?: error(UNUSED)

    /** Every use of the device reported, in order. */
    val uses = mutableListOf<DeviceUse>()

    override fun reportDeviceUse(use: DeviceUse) {
        uses += use
    }
}
