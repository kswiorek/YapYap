@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.media.ProfileImageKind
import org.yapyap.gui.prefs.RailSlot
import org.yapyap.gui.prefs.SpaceRail
import org.yapyap.gui.prefs.SpaceRailEntry
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.space.SpaceMediaKeys
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

class SpacesControllerTest {

    private fun spacesTest(test: suspend SpacesFixture.() -> Unit) = runTest { SpacesFixture(this).test() }

    @Test
    fun handingOver_pendingHandover_isShownUntilItIsAcknowledged() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        assertFalse(h.controller.handingOver.value)

        spaces.handovers.value = setOf(spaceId)
        runCurrent()
        assertEquals(true, h.controller.handingOver.value)

        spaces.handovers.value = emptySet()
        runCurrent()
        assertEquals(false, h.controller.handingOver.value)
    }

    @Test
    fun spaces_linkedRooms_areListedUnderTheirSpaceWithTheirType() = spacesTest {
        val rooms = listOf(
            linked(roomSpec(textRoom, "general")),
            linked(roomSpec(voiceRoom, "lounge", RoomType.VOICE_CHANNEL)),
        )
        val h = harness(fakeSpaces(rooms), rooms)
        runCurrent()

        val space = h.controller.spaces.value.single()
        assertEquals("Club", space.details.name)
        assertEquals(listOf("general", "lounge"), space.rooms.map { it.title })
        assertEquals(
            listOf(RoomType.TEXT_CHANNEL, RoomType.VOICE_CHANNEL),
            space.rooms.map { it.details.type },
        )
        assertTrue(space.canCreateRooms)
    }

    @Test
    fun spaces_roomBits_decideTheAccess() = spacesTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general", bits = setOf(AccessBit.READ, AccessBit.REACT))))
        val h = harness(fakeSpaces(rooms), rooms)
        runCurrent()

        val access = h.controller.spaces.value.single().rooms.single().access
        assertFalse(access.canWrite)
        assertTrue(access.canReact)
        assertFalse(access.canPin)
        assertFalse(access.archived)
    }

    @Test
    fun spaces_archivedRoom_readsOnlyWhateverItsBits() = spacesTest {
        val rooms = listOf(
            linked(roomSpec(textRoom, "old", bits = AccessBit.entries.toSet(), archived = true)),
        )
        val h = harness(fakeSpaces(rooms), rooms)
        runCurrent()

        assertEquals(
            RoomAccess(canWrite = false, canReact = false, canPin = false, archived = true),
            h.controller.spaces.value.single().rooms.single().access,
        )
    }

    @Test
    fun spaces_roomArchivedByItsSpace_readsOnlyAndIsNotMaskedAgainByTheSpace() = spacesTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general", archived = true)))
        val spaces = FakeSpaceService(
            listOf(spaceDetails(rooms.map { it.view }, archived = true)),
        )
        val h = harness(spaces, rooms)
        runCurrent()

        val access = h.controller.spaces.value.single().rooms.single().access
        assertFalse(access.canWrite)
        assertTrue(access.archived)
    }

    @Test
    fun spaces_archivedSpaceWithUnarchivedRoomView_leavesTheRoomAccessToTheCore() = spacesTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general")))
        val spaces = FakeSpaceService(listOf(spaceDetails(rooms.map { it.view }, archived = true)))
        val h = harness(spaces, rooms)
        runCurrent()

        assertFalse(h.controller.spaces.value.single().rooms.single().access.archived)
    }

    @Test
    fun spaces_memberRole_cannotCreateRooms() = spacesTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general")))
        val spaces = FakeSpaceService(
            listOf(spaceDetails(rooms.map { it.view }, localRole = RoomMemberRole.MEMBER)),
        )
        val h = harness(spaces, rooms)
        runCurrent()

        assertFalse(h.controller.spaces.value.single().canCreateRooms)
    }

    @Test
    fun toggleHidden_writesTheRoomIntoTheHiddenPrefsAndAgainRemovesIt() = spacesTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general")))
        val h = harness(fakeSpaces(rooms), rooms)

        h.controller.toggleHidden(textRoom)
        assertEquals(listOf(roomKey(textRoom)), h.prefs.prefs.value.hiddenRooms)
        h.controller.toggleHidden(textRoom)
        assertTrue(h.prefs.prefs.value.hiddenRooms.isEmpty())
    }

    @Test
    fun toggleMuted_writesTheRoomIntoTheMutedPrefs() = spacesTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general")))
        val h = harness(fakeSpaces(rooms), rooms)

        h.controller.toggleMuted(textRoom)

        assertEquals(listOf(roomKey(textRoom)), h.prefs.prefs.value.mutedRooms)
    }

    @Test
    fun spaces_roomListChanges_regroupsTheRowsWithoutReadingTheCore() = spacesTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general")))
        val h = harness(fakeSpaces(rooms), rooms)
        runCurrent()

        h.items.value = h.items.value.map { it.copy(title = "renamed") }
        runCurrent()

        assertEquals(listOf("renamed"), h.controller.spaces.value.single().rooms.map { it.title })
    }

    @Test
    fun spaces_roomNotInTheRoomList_isNotShownInItsSpace() = spacesTest {
        val rooms = listOf(linked(roomSpec(textRoom, "general")), linked(roomSpec(voiceRoom, "lounge")))
        val h = harness(fakeSpaces(rooms), rooms)
        h.items.value = h.items.value.filter { it.details.roomId == textRoom }
        runCurrent()

        assertEquals(listOf(textRoom), h.controller.spaces.value.single().rooms.map { it.details.roomId })
    }

    @Test
    fun spaces_rowsOfTheSpaceFollowTheSpacesRoomOrder() = spacesTest {
        val rooms = listOf(linked(roomSpec(voiceRoom, "lounge")), linked(roomSpec(textRoom, "general")))
        val h = harness(fakeSpaces(rooms), rooms)
        h.items.value = h.items.value.reversed()
        runCurrent()

        assertEquals(listOf(voiceRoom, textRoom), h.controller.spaces.value.single().rooms.map { it.details.roomId })
    }

    @Test
    fun acceptOffer_alreadyJoining_callsNothing() = spacesTest {
        val joining = offer().copy(joining = true)
        val h = harness(fakeSpaces(emptyList(), listOf(joining)), emptyList())

        h.controller.acceptOffer(joining)
        finish(h)

        assertTrue(h.spaces.accepted.isEmpty())
        assertTrue(h.toasts.value.isEmpty())
    }

    @Test
    fun dismissOffer_callsTheServiceWithoutAToast() = spacesTest {
        val h = harness(fakeSpaces(emptyList(), listOf(offer())), emptyList())

        h.controller.dismissOffer(offer())
        finish(h)

        assertEquals(listOf(spaceId to inviter), h.spaces.dismissed)
        assertTrue(h.toasts.value.isEmpty())
    }

    @Test
    fun createSpace_created_reportsItsId() = spacesTest {
        val created = SpaceId(RoomId(Uuid.random()))
        val spaces = fakeSpaces(emptyList())
        spaces.createSpaceResult = CreateResult.Created(created)
        val h = harness(spaces, emptyList())
        var reported: SpaceId? = null

        h.controller.createSpace("Club") { reported = it }
        finish(h)

        assertEquals(created, reported)
        assertEquals(listOf("Club"), spaces.createdSpaces)
    }

    @Test
    fun createRoom_passesNameTypeAndBitsAndReportsTheRoom() = spacesTest {
        val created = RoomId(Uuid.random())
        val spaces = fakeSpaces(emptyList())
        spaces.createRoomResult = CreateResult.Created(created)
        val h = harness(spaces, emptyList())
        var reported: RoomId? = null
        val bits = setOf(AccessBit.READ, AccessBit.WRITE)

        h.controller.createRoom(spaceId, "lounge", RoomType.VOICE_CHANNEL, bits) { reported = it }
        finish(h)

        assertEquals(created, reported)
        val request = spaces.createdRooms.single()
        assertEquals("lounge", request.name)
        assertEquals(RoomType.VOICE_CHANNEL, request.type)
        assertEquals(bits, request.bits)
    }

    @Test
    fun rail_newSpace_isAppendedToTheSavedOrder() = spacesTest {
        val h = harness(fakeSpaces(emptyList()), emptyList())

        runCurrent()
        assertEquals(listOf(spaceKey()), h.controller.rail.value.keys)
    }

    @Test
    fun rail_savedOrderOfGoneSpaces_isDropped() = spacesTest {
        val h = harness(fakeSpaces(emptyList()), emptyList())
        h.prefs.update { it.copy(spaceRail = SpaceRail(listOf(SpaceRailEntry.Space("gone")))) }

        runCurrent()
        assertEquals(listOf(spaceKey()), h.controller.rail.value.keys)
    }

    @Test
    fun moveSpace_intoANewSlot_isSavedInThePrefs() = spacesTest {
        val second = SpaceId(RoomId(Uuid.random()))
        val third = SpaceId(RoomId(Uuid.random()))
        val spaces = FakeSpaceService(
            listOf(spaceId, second, third).map { spaceDetails(emptyList()).copy(spaceId = it) },
        )
        val h = harness(spaces, emptyList())
        runCurrent()

        h.controller.moveSpace(roomKey(third.roomId), RailSlot(null, 0))

        assertEquals(
            listOf(roomKey(third.roomId), spaceKey(), roomKey(second.roomId)),
            h.prefs.prefs.value.spaceRail.keys,
        )
    }

    @Test
    fun stack_twoSpaces_makeAFolderThatToggles() = spacesTest {
        val other = SpaceId(RoomId(Uuid.random()))
        val spaces = FakeSpaceService(listOf(spaceDetails(emptyList()), spaceDetails(emptyList()).copy(spaceId = other)))
        val h = harness(spaces, emptyList())
        runCurrent()

        h.controller.stack(spaceKey(), roomKey(other.roomId))
        val folder = h.prefs.prefs.value.spaceRail.entries.single() as SpaceRailEntry.Folder
        assertFalse(folder.expanded)
        h.controller.toggleFolder(folder.id)

        assertTrue((h.prefs.prefs.value.spaceRail.entries.single() as SpaceRailEntry.Folder).expanded)
    }

    @Test
    fun saveSpace_nothingChanged_writesNothingAndReportsSaved() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())

        val saved = save(h, SpaceDraft.of(rolesDetails(customRole("1"))))

        assertTrue(saved)
        assertTrue(spaces.calls.isEmpty())
    }

    @Test
    fun saveSpace_nameAndDescription_sendsOneTrimmedSpaceCall() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val draft = SpaceDraft.of(rolesDetails()).withName(" Chess ").withDescription(" Night ")

        val saved = save(h, draft)

        assertTrue(saved)
        assertEquals(listOf(mapOf<String, String?>("name" to "Chess", "description" to "Night")), spaces.metadataSets)
        assertEquals(listOf("space"), spaces.calls)
    }

    @Test
    fun saveSpace_pictures_areWrittenAfterTheSpaceMetadataAndBeforeTheRoles() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val replace = ProfileImageChange.Replace(picture())
        val draft = SpaceDraft.of(withBanner()).withName("Chess").withMedia(SpaceMediaKeys.ICON, replace)
            .withMedia(SpaceMediaKeys.BANNER, ProfileImageChange.Remove)
            .withNewRole(RoleId(Uuid.random()), "Mods")

        val saved = save(h, draft)

        assertTrue(saved)
        assertEquals(listOf("space", "media", "create"), spaces.calls.take(3))
        assertEquals(
            listOf(mapOf(SpaceMediaKeys.ICON to replace, SpaceMediaKeys.BANNER to ProfileImageChange.Remove)),
            spaces.mediaSets,
        )
    }

    @Test
    fun saveSpace_onlyPictures_writesNoMetadata() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val draft = SpaceDraft.of(rolesDetails()).withMedia(SpaceMediaKeys.ICON, ProfileImageChange.Replace(picture()))

        save(h, draft)

        assertEquals(listOf("media"), spaces.calls)
    }

    @Test
    fun chooseImage_readableFile_handsOverThePreparedCopyForTheKind() = spacesTest {
        val h = harness(fakeSpaces(emptyList()), emptyList())
        var chosen: PickedFile? = null

        h.controller.chooseImage(ProfileImageKind.Avatar) { chosen = it }
        runCurrent()

        assertEquals(h.images.prepared, chosen)
        assertEquals(listOf(ProfileImageKind.Avatar), h.images.prepareKinds)
    }

    @Test
    fun chooseImage_pickerCancelled_doesNothing() = spacesTest {
        val h = harness(fakeSpaces(emptyList()), emptyList())
        h.images.picked = null

        h.controller.chooseImage(ProfileImageKind.Avatar) { error("nothing was chosen") }
        runCurrent()

        assertTrue(h.images.prepareKinds.isEmpty())
        assertTrue(h.toasts.value.isEmpty())
    }

    @Test
    fun discardImages_onlyReplacements_deleteTheirPreparedFiles() = spacesTest {
        val h = harness(fakeSpaces(emptyList()), emptyList())
        val file = picture()

        h.controller.discardImages(
            listOf(
                ProfileImageChange.Replace(file),
                ProfileImageChange.Remove,
                ProfileImageChange.Keep
            )
        )

        assertEquals(listOf(file), h.images.discarded)
    }

    @Test
    fun styleFolder_nameAndColour_areKeptInThePreferences() = spacesTest {
        val other = SpaceId(RoomId(Uuid.random()))
        val spaces = FakeSpaceService(listOf(spaceDetails(emptyList()), spaceDetails(emptyList()).copy(spaceId = other)))
        val h = harness(spaces, emptyList())
        runCurrent()
        h.controller.stack(spaceKey(), roomKey(other.roomId))
        val folder = h.prefs.prefs.value.spaceRail.entries.single() as SpaceRailEntry.Folder

        h.controller.styleFolder(folder.id, "Chess", "#3498DB")

        val styled = h.prefs.prefs.value.spaceRail.entries.single() as SpaceRailEntry.Folder
        assertEquals("Chess", styled.name)
        assertEquals("#3498DB", styled.colour)
    }

    @Test
    fun saveSpace_newRole_createsOnceThenUsesTheReturnedIdForAccessAndHolders() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val real = RoleId(Uuid.random())
        spaces.createRoleResult = CreateResult.Created(real)
        val h = harness(spaces, emptyList())
        val temporary = RoleId(Uuid.random())
        val draft = SpaceDraft.of(rolesDetails(customRole("V"))).withNewRole(temporary, " Mods ")
            .coloured(temporary, "#3498DB").withBit(temporary, textRoom, AccessBit.READ, true)
            .withHolder(temporary, bob, true)

        val saved = save(h, draft)

        assertTrue(saved)
        val fields = spaces.createdRoles.single()
        assertEquals("Mods", fields[SpaceMetadataKeys.NAME])
        assertEquals("#3498DB", fields[SpaceMetadataKeys.COLOUR])
        assertTrue(fields.getValue(SpaceMetadataKeys.ORDER) < "V")
        assertEquals(listOf(Triple(textRoom, real, setOf(AccessBit.READ))), spaces.accessSets)
        assertEquals(listOf(bob to real), spaces.assigned)
        assertTrue(spaces.roleMetadataSets.isEmpty())
    }

    @Test
    fun saveSpace_changedRole_sendsOneMetadataCallWithOnlyTheChangedKeys() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val mods = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(mods)).renamed(mods.roleId, "Mods")
            .coloured(mods.roleId, "#E74C3C").hoisted(mods.roleId, true)

        save(h, draft)

        val expected = mapOf<String, String?>(
            SpaceMetadataKeys.NAME to "Mods",
            SpaceMetadataKeys.COLOUR to "#E74C3C",
            SpaceMetadataKeys.HOIST to "true",
        )
        assertEquals(listOf(mods.roleId to expected), spaces.roleMetadataSets)
    }

    @Test
    fun saveSpace_movedRole_writesOnlyThatRolesOrderKey() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val top = customRole("1")
        val middle = customRole("3")
        val bottom = customRole("5")
        val draft = SpaceDraft.of(rolesDetails(bottom, top, middle)).moved(top.roleId, up = false)

        save(h, draft)

        val (written, fields) = spaces.roleMetadataSets.single()
        val key = fields.getValue(SpaceMetadataKeys.ORDER)!!
        assertEquals(top.roleId, written)
        assertTrue("3" < key && key < "5")
    }

    @Test
    fun saveSpace_changedAccess_writesOnlyTheChangedPair() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val mods = customRole("1", mapOf(textRoom to setOf(AccessBit.READ)))
        val draft = SpaceDraft.of(rolesDetails(mods)).withBit(mods.roleId, textRoom, AccessBit.PIN, true)

        save(h, draft)

        val bits = setOf(AccessBit.READ, AccessBit.PIN)
        assertEquals(listOf(Triple(textRoom, mods.roleId, bits)), spaces.accessSets)
        assertEquals(listOf("access"), spaces.calls)
    }

    @Test
    fun saveSpace_changedHolders_assignsAndUnassignsOnlyTheDifference() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val mods = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(mods)).withHolder(mods.roleId, bob, false)
            .withHolder(mods.roleId, carol, true)

        save(h, draft)

        assertEquals(listOf(bob to mods.roleId), spaces.unassigned)
        assertEquals(listOf(carol to mods.roleId), spaces.assigned)
    }

    @Test
    fun saveSpace_deletedRole_isDeletedWithoutItsOtherChanges() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val mods = customRole("1")
        val draft = SpaceDraft.of(rolesDetails(mods)).renamed(mods.roleId, "x")
            .withBit(mods.roleId, textRoom, AccessBit.READ, true).withoutRole(mods.roleId)

        save(h, draft)

        assertEquals(listOf(mods.roleId), spaces.deletedRoles)
        assertEquals(listOf("delete"), spaces.calls)
    }

    @Test
    fun saveSpace_everyKindOfChange_isWrittenInTheDocumentedOrder() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val kept = customRole("3")
        val doomed = customRole("5")
        val temporary = RoleId(Uuid.random())
        val draft = SpaceDraft.of(rolesDetails(kept, doomed)).withName("Chess")
            .withNewRole(temporary, "New").coloured(kept.roleId, "#E74C3C")
            .withBit(kept.roleId, textRoom, AccessBit.READ, true)
            .withHolder(kept.roleId, carol, true).withHolder(kept.roleId, bob, false)
            .withoutRole(doomed.roleId)

        save(h, draft)

        assertEquals(listOf("space", "create", "metadata", "access", "assign", "unassign", "delete"), spaces.calls)
    }

    @Test
    fun saveSpace_whileRunning_busyIsTrueUntilTheCallsEnd() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val gate = CompletableDeferred<Unit>()
        spaces.metadataGate = gate
        val h = harness(spaces, emptyList())
        var saved = false

        h.controller.saveSpace(
            SpaceDraft.of(rolesDetails()).withName("Chess"),
            onSaved = { saved = true },
            onStopped = {})

        assertTrue(h.controller.busy.value)
        assertFalse(saved)
        gate.complete(Unit)
        finish(h)
        assertTrue(saved)
        assertFalse(h.controller.busy.value)
    }

    @Test
    fun canInvite_adminOfClosedSpace_isTrue() = spacesTest {
        assertTrue(item(localRole = RoomMemberRole.ADMIN, joinPolicy = JoinPolicy.CLOSED).canInvite)
    }

    @Test
    fun canInvite_memberOfClosedSpace_isFalse() = spacesTest {
        assertFalse(item(localRole = RoomMemberRole.MEMBER, joinPolicy = JoinPolicy.CLOSED).canInvite)
    }

    @Test
    fun canInvite_memberOfOpenSpace_isTrue() = spacesTest {
        assertTrue(item(localRole = RoomMemberRole.MEMBER, joinPolicy = JoinPolicy.OPEN).canInvite)
    }

    @Test
    fun canInvite_archivedSpaceAdmin_isTrue() = spacesTest {
        assertTrue(item(localRole = RoomMemberRole.ADMIN, joinPolicy = JoinPolicy.CLOSED, archived = true).canInvite)
    }

    @Test
    fun canInvite_archivedSpaceMemberOfClosedSpace_isFalse() = spacesTest {
        assertFalse(item(localRole = RoomMemberRole.MEMBER, joinPolicy = JoinPolicy.CLOSED, archived = true).canInvite)
    }

    @Test
    fun inviteCandidates_admin_skipsSelfMembersAndBannedButKeepsInvited() = spacesTest {
        val members = listOf(
            member(bob, RoomMemberStatus.ACTIVE),
            member(carol, RoomMemberStatus.BANNED),
            member(inviter, RoomMemberStatus.INVITED),
        )
        val accounts = listOf(local, bob, carol, inviter, AccountId("dave")).map { account(it) }

        val candidates = item(members = members).inviteCandidates(accounts, local)

        assertEquals(listOf(inviter, AccountId("dave")), candidates.map { it.accountId })
    }

    @Test
    fun inviteCandidates_memberSharing_skipsInvitedToo() = spacesTest {
        val members = listOf(member(inviter, RoomMemberStatus.INVITED), member(bob, RoomMemberStatus.REMOVED))
        val space = item(localRole = RoomMemberRole.MEMBER, joinPolicy = JoinPolicy.OPEN, members = members)

        val candidates = space.inviteCandidates(listOf(inviter, bob).map { account(it) }, local)

        assertEquals(listOf(bob), candidates.map { it.accountId })
    }

    @Test
    fun placeRoom_swappedRooms_writeASingleOrderKey() = spacesTest {
        val rooms = treeRooms()
        val h = harness(fakeSpaces(rooms), rooms)
        runCurrent()
        var settled = false

        h.controller.placeRoom(h.controller.spaces.value.single(), voiceRoom, RoomSlot("Chat", null)) { settled = true }
        finish(h)

        assertEquals(setOf("order"), h.spaces.roomMetadataSets.single().second.keys)
        assertTrue(settled)
    }

    @Test
    fun placeRoom_droppedOutOfItsCategory_alsoRemovesTheCategory() = spacesTest {
        val rooms = treeRooms()
        val h = harness(fakeSpaces(rooms), rooms)
        runCurrent()

        h.controller.placeRoom(h.controller.spaces.value.single(), textRoom, RoomSlot(null, null)) { }
        finish(h)

        assertEquals(mapOf<String, String?>("category" to null), h.spaces.roomMetadataSets.single().second)
    }

    @Test
    fun placeRoom_sameSlot_writesNothingButSettles() = spacesTest {
        val rooms = treeRooms()
        val h = harness(fakeSpaces(rooms), rooms)
        runCurrent()
        var settled = false

        h.controller.placeRoom(h.controller.spaces.value.single(), textRoom, RoomSlot("Chat", null)) { settled = true }
        finish(h)

        assertTrue(h.spaces.roomMetadataSets.isEmpty())
        assertTrue(settled)
    }

    @Test
    fun moveRoomToCategory_newName_writesCategoryAndOrderInOneCallThenReportsDone() = spacesTest {
        val rooms = treeRooms()
        val h = harness(fakeSpaces(rooms), rooms)
        runCurrent()
        var done = false

        h.controller.moveRoomToCategory(h.controller.spaces.value.single(), textRoom, "Games") { done = true }
        finish(h)

        val (roomId, fields) = h.spaces.roomMetadataSets.single()
        assertEquals(textRoom, roomId)
        assertEquals("Games", fields["category"])
        assertTrue(fields.getValue("order")!! > "4")
        assertTrue(done)
    }

    @Test
    fun renameCategory_writesTheNewNameOnEachRoomOfIt() = spacesTest {
        val rooms = treeRooms()
        val h = harness(fakeSpaces(rooms), rooms)
        runCurrent()

        h.controller.renameCategory(h.controller.spaces.value.single(), "Chat", "Talk") { }
        finish(h)

        assertEquals(
            mapOf(textRoom to mapOf<String, String?>("category" to "Talk"), voiceRoom to mapOf("category" to "Talk")),
            h.spaces.roomMetadataSets.toMap(),
        )
    }

    @Test
    fun setRoomArchived_publishesTheFlagForTheRoom() = spacesTest {
        val rooms = treeRooms()
        val h = harness(fakeSpaces(rooms), rooms)

        h.controller.setRoomArchived(spaceId, textRoom, archived = true)
        finish(h)

        assertEquals(listOf(textRoom to true), h.spaces.roomArchives)
    }

    @Test
    fun roomAccess_withoutBits_isReadOnly() {
        assertEquals(
            RoomAccess(canWrite = false, canReact = false, canPin = false, archived = false),
            roomAccess(setOf(AccessBit.READ), archived = false)
        )
    }

    @Test
    fun roomAccess_withAllBits_allowsEverythingUntilArchived() {
        val bits = AccessBit.entries.toSet()
        assertTrue(roomAccess(bits, archived = false).let { it.canWrite && it.canReact && it.canPin })
        assertEquals(
            RoomAccess(canWrite = false, canReact = false, canPin = false, archived = true),
            roomAccess(bits, archived = true),
        )
    }

    @Test
    fun manageMember_eachAction_callsItsServiceMethodForTheTarget() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val expected = mapOf(
            MemberAction.KICK to "kick:bob",
            MemberAction.BAN to "ban:bob",
            MemberAction.UNBAN to "unban:bob",
            MemberAction.GRANT_ADMIN to "grantAdmin:bob",
            MemberAction.REVOKE_ADMIN to "revokeAdmin:bob",
            MemberAction.WITHDRAW_INVITE to "withdraw:bob",
        )

        for ((action, call) in expected) {
            h.controller.manageMember(spaceId, bob, action)
            finish(h)
            assertEquals(call, spaces.memberCalls.last())
        }

        assertEquals(expected.size, spaces.memberCalls.size)
        assertTrue(h.toasts.value.isEmpty())
    }

    @Test
    fun setSpaceArchived_archivesOrUnarchives() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())

        h.controller.setSpaceArchived(spaceId, true)
        finish(h)
        h.controller.setSpaceArchived(spaceId, false)
        finish(h)

        assertEquals(listOf("archive", "unarchive"), spaces.memberCalls)
    }

    @Test
    fun leaveSpace_member_leavesWithoutSuccessorAndReportsIt() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        var left = false

        h.controller.leaveSpace(spaceId, null) { left = true }
        finish(h)

        assertEquals(listOf<AccountId?>(null), spaces.leaves)
        assertTrue(left)
    }

    @Test
    fun leaveSpace_owner_passesTheSuccessor() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())

        h.controller.leaveSpace(spaceId, bob) {}
        finish(h)

        assertEquals(listOf<AccountId?>(bob), spaces.leaves)
    }

    @Test
    fun saveSpace_joinPolicy_isWrittenAfterTheSpaceMetadataAndBeforeThePictures() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())
        val draft = SpaceDraft.of(rolesDetails()).withName("Chess").withJoinPolicy(JoinPolicy.CLOSED)
            .withMedia(SpaceMediaKeys.ICON, ProfileImageChange.Replace(picture()))

        save(h, draft)

        assertEquals(listOf("space", "policy", "media"), spaces.calls)
        assertEquals(listOf(JoinPolicy.CLOSED), spaces.policies)
    }

    @Test
    fun saveSpace_onlyJoinPolicy_writesNoMetadata() = spacesTest {
        val spaces = fakeSpaces(emptyList())
        val h = harness(spaces, emptyList())

        save(h, SpaceDraft.of(rolesDetails()).withJoinPolicy(JoinPolicy.CLOSED))

        assertEquals(listOf("policy"), spaces.calls)
    }
}
