package org.yapyap.gui.state

import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.io.files.Path
import org.yapyap.gui.media.ProfileImageKind
import org.yapyap.gui.platform.LocalFile
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.ToastKind
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.identity.AccountAvailability
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.identity.ProfileImage
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceMediaKeys
import org.yapyap.orchestrator.runtime.space.SpaceMemberView
import org.yapyap.orchestrator.runtime.space.SpaceOfferView
import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import org.yapyap.orchestrator.runtime.space.SpaceRoomView
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.FileId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

/** A [SpacesController] over a [FakeSpaceService], with one space of id [spaceId]; [harness] builds it. */
class SpacesFixture(private val scope: TestScope) {
    val inviter = AccountId("alice")
    val spaceId = SpaceId(RoomId(Uuid.random()))
    val textRoom = RoomId(Uuid.random())
    val voiceRoom = RoomId(Uuid.random())

    class RoomSpec(
        val id: RoomId,
        val name: String,
        val type: RoomType,
        val bits: Set<AccessBit>,
        val archived: Boolean,
    )

    fun roomSpec(
        id: RoomId,
        name: String,
        type: RoomType = RoomType.TEXT_CHANNEL,
        bits: Set<AccessBit> = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT),
        archived: Boolean = false,
    ) = RoomSpec(id, name, type, bits, archived)

    fun spaceDetails(
        rooms: List<SpaceRoomView>,
        archived: Boolean = false,
        localRole: RoomMemberRole = RoomMemberRole.ADMIN,
        joinPolicy: JoinPolicy = JoinPolicy.OPEN,
        members: List<SpaceMemberView> = emptyList(),
    ) = RoomFixtures.space(
        rooms, archived = archived, localRole = localRole, joinPolicy = joinPolicy, members = members, spaceId = spaceId,
    )

    fun offer() = SpaceOfferView(spaceId, inviter, "Club", Instant.fromEpochMilliseconds(0), joining = false)

    /** The picker and the image preparation, driven by the test: [prepared] null means the file cannot be read. */
    class ImageDoubles {
        val file = LocalFile("a.png", "image/png", 10, FileSource.LocalPath(Path("/tmp/a.png")))
        var picked: LocalFile? = file
        var prepared: PickedFile? =
            PickedFile("a.jpg", "image/jpeg", FileSource.LocalPath(Path("/tmp/prepared.jpg")), keepCopy = true)
        val prepareKinds = mutableListOf<ProfileImageKind>()
        val discarded = mutableListOf<PickedFile>()
    }

    class Harness(
        val images: ImageDoubles,
        val spaces: FakeSpaceService,
        val controller: SpacesController,
        /** The scope [controller] works on. */
        val scope: CoroutineScope,
        val prefs: UiPreferencesController,
        val settings: FakeAccountSettingsService,
        val items: MutableStateFlow<List<RoomListItem>>,
        val toasts: MutableStateFlow<List<Pair<String, ToastKind>>>,
    )

    fun harness(spaces: FakeSpaceService, rooms: List<RoomView>): Harness {
        val prefs = memoryPrefs(scope.backgroundScope)
        val toasts = MutableStateFlow<List<Pair<String, ToastKind>>>(emptyList())
        val runtime = FakeOrchestratorRuntime(identity = FakeIdentityService(), spaces = spaces)
        val items = MutableStateFlow(rooms.map { it.item })
        val images = ImageDoubles()
        val controllerScope = scope.childScope()
        val settings = FakeAccountSettingsService()
        val notify: (String, ToastKind) -> Unit = { text, kind -> toasts.value += text to kind }
        val controller = SpacesController(
            controllerScope, runtime, prefs, AccountSettingsController(controllerScope, settings, notify), items,
            pickImage = { images.picked },
            prepareImage = { _, kind ->
                images.prepareKinds += kind
                images.prepared
            },
            discardImage = { images.discarded += it },
            notify = notify,
        )
        return Harness(images, spaces, controller, controllerScope, prefs, settings, items, toasts)
    }

    class RoomView(val view: SpaceRoomView, val item: RoomListItem)

    fun linked(spec: RoomSpec) = RoomView(
        SpaceRoomView(spec.id, emptyMap()),
        RoomFixtures.item(
            RoomFixtures.room(
                name = spec.name, type = spec.type, spaceId = spaceId, archived = spec.archived,
                accessBits = spec.bits, id = spec.id,
            ),
        ),
    )

    fun fakeSpaces(rooms: List<RoomView>, offers: List<SpaceOfferView> = emptyList()) = FakeSpaceService(
        listOf(spaceDetails(rooms.map { it.view })),
        offers,
    )

    fun spaceKey() = roomKey(spaceId.roomId)

    val defaultRole = RoleId(Uuid.random())

    fun customRole(
        order: String?,
        bits: Map<RoomId, Set<AccessBit>> = emptyMap(),
        id: RoleId = RoleId(Uuid.random()),
    ) = SpaceRoleView(id, if (order == null) emptyMap() else mapOf(SpaceMetadataKeys.ORDER to order), bits)

    val all = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN)

    /** A space with one text room, an `ACTIVE` member holding every custom role, and the given custom roles. */
    fun rolesDetails(vararg custom: SpaceRoleView) =
        spaceDetails(listOf(SpaceRoomView(textRoom, emptyMap()))).copy(
        defaultRoleId = defaultRole,
        roles = listOf(SpaceRoleView(defaultRole, emptyMap(), mapOf(textRoom to all))) + custom,
        members = listOf(
            SpaceMemberView(
                bob,
                RoomMemberRole.MEMBER,
                RoomMemberStatus.ACTIVE,
                custom.map { it.roleId }.toSet()
            )
        ),
    )

    fun picture(name: String = "new.jpg") =
        PickedFile(name, "image/jpeg", FileSource.LocalPath(Path("/tmp/$name")), keepCopy = true)

    fun withBanner(): SpaceDetails = rolesDetails().copy(
        media = mapOf(SpaceMediaKeys.BANNER to ProfileImage(FileId("b".repeat(64)), "image/png", 10L, null)),
    )

    val bob = AccountId("bob")
    val carol = AccountId("carol")
    val local = AccountId("local")

    fun account(id: AccountId) = AccountView(
        accountId = id,
        displayName = id.id,
        role = AccountRole.MEMBER,
        status = IdentityStatus.ACTIVE,
        isLocal = id == local,
        availability = AccountAvailability(AvailabilityLabel.entries.first(), null),
        devices = emptyList(),
    )

    fun member(id: AccountId, status: RoomMemberStatus) =
        SpaceMemberView(id, RoomMemberRole.MEMBER, status, emptySet())

    fun item(
        localRole: RoomMemberRole = RoomMemberRole.ADMIN,
        joinPolicy: JoinPolicy = JoinPolicy.CLOSED,
        archived: Boolean = false,
        members: List<SpaceMemberView> = emptyList(),
    ) = SpaceListItem(spaceDetails(emptyList(), archived, localRole, joinPolicy, members), emptyList())

    fun withMetadata(view: RoomView, vararg fields: Pair<String, String>) =
        RoomView(view.view.copy(metadata = fields.toMap()), view.item)

    fun treeRooms() = listOf(
        withMetadata(linked(roomSpec(textRoom, "general")), "category" to "Chat", "order" to "2"),
        withMetadata(linked(roomSpec(voiceRoom, "lounge")), "category" to "Chat", "order" to "4"),
    )

    fun runCurrent() = scope.runCurrent()

    /** Runs what the last call started to its end; for a call that shows no text. */
    fun finish(h: Harness) {
        runCurrent()
        assertFalse(h.controller.busy.value)
    }

    /** Waits for a call that shows a text to end. */
    suspend fun awaitIdle(controller: SpacesController) {
        awaitSignal { controller.busy.first { !it } }
    }

    suspend fun awaitToast(h: Harness) {
        awaitSignal { h.toasts.first { it.isNotEmpty() } }
    }

    /** Starts saving [draft]; completes with null once all is written, else with the rebased draft of a stopped save. */
    private fun startSave(h: Harness, draft: SpaceDraft): CompletableDeferred<SpaceDraft?> {
        val done = CompletableDeferred<SpaceDraft?>()
        h.controller.saveSpace(draft, onSaved = { done.complete(null) }, onStopped = { done.complete(it) })
        return done
    }

    /** Saves [draft] where no write fails: true when everything was written. */
    fun save(h: Harness, draft: SpaceDraft): Boolean {
        val done = startSave(h, draft)
        finish(h)
        return done.isCompleted && done.getCompleted() == null
    }

    /** Saves [draft] where a write is refused, and waits for the draft the stopped save hands back. */
    suspend fun stoppedSave(h: Harness, draft: SpaceDraft): SpaceDraft {
        val done = startSave(h, draft)
        val rebased = awaitSignal { done.await() }
        awaitIdle(h.controller)
        return assertNotNull(rebased, "the save was not stopped")
    }
}
