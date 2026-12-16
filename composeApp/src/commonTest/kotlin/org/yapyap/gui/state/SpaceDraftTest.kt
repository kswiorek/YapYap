package org.yapyap.gui.state

import kotlinx.io.files.Path
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.identity.ProfileImage
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceMediaKeys
import org.yapyap.orchestrator.runtime.space.SpaceMemberView
import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import org.yapyap.orchestrator.runtime.space.SpaceRoomView
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.SpaceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class SpaceDraftTest {
    private val general = RoomId(Uuid.random())
    private val lounge = RoomId(Uuid.random())
    private val bob = AccountId("bob")
    private val carol = AccountId("carol")
    private val defaultId = RoleId(Uuid.random())

    private val see = setOf(AccessBit.READ)
    private val all = setOf(AccessBit.READ, AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN)

    private fun role(
        key: String?,
        bits: Map<RoomId, Set<AccessBit>> = emptyMap(),
        extra: Map<String, String> = emptyMap(),
        id: RoleId = RoleId(Uuid.random()),
    ) = SpaceRoleView(id, (if (key == null) emptyMap() else mapOf(SpaceMetadataKeys.ORDER to key)) + extra, bits)

    private fun details(
        defaultBits: Map<RoomId, Set<AccessBit>> = mapOf(general to all, lounge to all),
        vararg custom: SpaceRoleView,
        members: List<SpaceMemberView> = emptyList(),
        metadata: Map<String, String> = emptyMap(),
        media: Map<String, ProfileImage> = emptyMap(),
    ) = SpaceDetails(
        spaceId = SpaceId(RoomId(Uuid.random())),
        name = "Club",
        archived = false,
        joinPolicy = JoinPolicy.OPEN,
        localRole = RoomMemberRole.ADMIN,
        defaultRoleId = defaultId,
        roles = listOf(SpaceRoleView(defaultId, emptyMap(), defaultBits)) + custom,
        metadata = metadata,
        media = media,
        members = members,
        rooms = listOf(
            SpaceRoomView(general, emptyMap()),
            SpaceRoomView(lounge, emptyMap()),
        ),
    )

    private fun member(id: AccountId, roles: Set<RoleId> = emptySet()) =
        SpaceMemberView(id, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, roles)

    @Test
    fun of_openedDraft_hasNoChanges() {
        val mods = role("1", mapOf(general to see), mapOf(SpaceMetadataKeys.NAME to "Mods"))
        val draft = SpaceDraft.of(details(custom = arrayOf(mods), members = listOf(member(bob, setOf(mods.roleId)))))

        assertFalse(draft.dirty)
        assertTrue(draft.diff().isEmpty)
    }

    @Test
    fun of_rolesWithoutValidOrderKeys_stillHaveNoChanges() {
        val draft = SpaceDraft.of(details(custom = arrayOf(role(null), role("10"), role("5"), role("5"))))

        assertFalse(draft.dirty)
    }

    @Test
    fun diff_nameAndDescription_listOnlyWhatChanged() {
        val draft = SpaceDraft.of(details(metadata = mapOf("description" to "old")))

        assertEquals(mapOf<String, String?>("name" to "Chess"), draft.withName(" Chess ").diff().space)
        assertEquals(mapOf<String, String?>("description" to "new"), draft.withDescription(" new ").diff().space)
        assertEquals(mapOf<String, String?>("description" to null), draft.withDescription("  ").diff().space)
    }

    @Test
    fun diff_revertedEdit_isNotDirty() {
        val draft = SpaceDraft.of(details()).withName("Other").withName("Club")

        assertFalse(draft.dirty)
    }

    @Test
    fun valid_blankName_isFalse() {
        assertFalse(SpaceDraft.of(details()).withName("  ").valid)
    }

    @Test
    fun diff_roleMetadata_listsOnlyChangedKeys() {
        val mods = role("1", extra = mapOf(SpaceMetadataKeys.NAME to "Mods", SpaceMetadataKeys.COLOUR to "#E74C3C"))
        val draft = SpaceDraft.of(details(custom = arrayOf(mods)))

        val update = draft.coloured(mods.roleId, null).hoisted(mods.roleId, true).diff().updated.single()

        assertEquals(mods.roleId, update.roleId)
        assertEquals(
            mapOf<String, String?>(SpaceMetadataKeys.COLOUR to null, SpaceMetadataKeys.HOIST to "true"),
            update.fields
        )
    }

    @Test
    fun diff_blankRoleName_removesTheKey() {
        val mods = role("1", extra = mapOf(SpaceMetadataKeys.NAME to "Mods"))
        val draft = SpaceDraft.of(details(custom = arrayOf(mods)))

        val update = draft.renamed(mods.roleId, "  ").diff().updated.single()

        assertEquals(mapOf<String, String?>(SpaceMetadataKeys.NAME to null), update.fields)
    }

    @Test
    fun diff_defaultRoleRename_isAnUpdateOfTheDefaultRole() {
        val update = SpaceDraft.of(details()).renamed(defaultId, "Everyone").diff().updated.single()

        assertEquals(defaultId, update.roleId)
        assertEquals(mapOf<String, String?>(SpaceMetadataKeys.NAME to "Everyone"), update.fields)
    }

    @Test
    fun diff_changedAccess_listsOnlyThatPair() {
        val mods = role("1", mapOf(general to see))
        val draft = SpaceDraft.of(details(custom = arrayOf(mods)))

        val change = draft.withBit(mods.roleId, general, AccessBit.WRITE, true).diff().access.single()

        assertEquals(AccessChange(mods.roleId, general, setOf(AccessBit.READ, AccessBit.WRITE)), change)
    }

    @Test
    fun diff_holders_listAssignmentsAndRemovals() {
        val mods = role("1")
        val draft = SpaceDraft.of(details(custom = arrayOf(mods), members = listOf(member(bob, setOf(mods.roleId)))))

        val diff = draft.withHolder(mods.roleId, bob, false).withHolder(mods.roleId, carol, true).diff()

        assertEquals(listOf(RoleHolding(mods.roleId, carol)), diff.assigned)
        assertEquals(listOf(RoleHolding(mods.roleId, bob)), diff.unassigned)
    }

    @Test
    fun diff_deletedRole_isTheOnlyChangeOfThatRole() {
        val mods = role("1", mapOf(general to see))
        val draft = SpaceDraft.of(details(custom = arrayOf(mods)))

        val diff = draft.renamed(mods.roleId, "x").withBit(mods.roleId, general, AccessBit.WRITE, true)
            .withoutRole(mods.roleId).diff()

        assertEquals(listOf(mods.roleId), diff.deleted)
        assertTrue(diff.updated.isEmpty() && diff.access.isEmpty() && diff.assigned.isEmpty())
    }

    @Test
    fun diff_newRole_isCreatedWithItsMetadataAndAKeyAheadOfTheFirst() {
        val first = role("V")
        val created = RoleId(Uuid.random())
        val draft = SpaceDraft.of(details(custom = arrayOf(first)))
            .withNewRole(created, "Mods").coloured(created, "#3498DB").hoisted(created, true)
            .withBit(created, general, AccessBit.READ, true).withHolder(created, bob, true)

        val diff = draft.diff()

        val creation = diff.created.single()
        assertEquals(created, creation.roleId)
        assertEquals("Mods", creation.fields[SpaceMetadataKeys.NAME])
        assertEquals("#3498DB", creation.fields[SpaceMetadataKeys.COLOUR])
        assertEquals("true", creation.fields[SpaceMetadataKeys.HOIST])
        assertTrue(creation.fields.getValue(SpaceMetadataKeys.ORDER) < "V")
        assertEquals(listOf(AccessChange(created, general, see)), diff.access)
        assertEquals(listOf(RoleHolding(created, bob)), diff.assigned)
        assertTrue(diff.updated.isEmpty())
    }

    @Test
    fun diff_newRoleRemovedAgain_isNotDirty() {
        val created = RoleId(Uuid.random())

        val draft = SpaceDraft.of(details()).withNewRole(created, "Mods").withoutRole(created)

        assertFalse(draft.dirty)
    }

    @Test
    fun diff_movedRole_writesOnlyItsOrderKey() {
        val a = role("1")
        val b = role("3")
        val c = role("5")
        val draft = SpaceDraft.of(details(custom = arrayOf(a, b, c)))

        val update = draft.moved(a.roleId, up = false).diff().updated.single()

        assertEquals(a.roleId, update.roleId)
        assertEquals(setOf(SpaceMetadataKeys.ORDER), update.fields.keys)
        val key = update.fields.getValue(SpaceMetadataKeys.ORDER)!!
        assertTrue("3" < key && key < "5")
    }

    @Test
    fun moved_pastTheEnds_changesNothing() {
        val a = role("1")
        val b = role("3")
        val draft = SpaceDraft.of(details(custom = arrayOf(a, b)))

        assertEquals(draft, draft.moved(a.roleId, up = true))
        assertEquals(draft, draft.moved(b.roleId, up = false))
    }

    @Test
    fun moved_backToWhereItWas_isNotDirty() {
        val a = role("1")
        val b = role("3")
        val draft = SpaceDraft.of(details(custom = arrayOf(a, b)))

        assertFalse(draft.moved(a.roleId, up = false).moved(a.roleId, up = true).dirty)
    }

    @Test
    fun withBit_defaultSeeOff_clearsItsOtherBitsAndDisablesThem() {
        val draft = SpaceDraft.of(details()).withBit(defaultId, general, AccessBit.READ, false)

        assertEquals(emptySet(), draft.defaultRole.bits(general))
        assertFalse(draft.bitEnabled(defaultId, general, AccessBit.WRITE))
        assertEquals(all, draft.defaultRole.bits(lounge))
    }

    @Test
    fun withBit_defaultSeeBackOn_leavesTheOthersOffButEnabled() {
        val draft = SpaceDraft.of(details()).withBit(defaultId, general, AccessBit.READ, false)
            .withBit(defaultId, general, AccessBit.READ, true)

        assertEquals(see, draft.defaultRole.bits(general))
        assertTrue(draft.bitEnabled(defaultId, general, AccessBit.WRITE))
    }

    @Test
    fun withBit_defaultWriteWithoutSee_isIgnored() {
        val draft = SpaceDraft.of(details(defaultBits = emptyMap()))

        assertEquals(draft, draft.withBit(defaultId, general, AccessBit.WRITE, true))
    }

    @Test
    fun withBit_customWriteWhenNeitherSees_isIgnored() {
        val mods = role("1")
        val draft = SpaceDraft.of(details(defaultBits = emptyMap(), custom = arrayOf(mods)))

        assertFalse(draft.bitEnabled(mods.roleId, general, AccessBit.REACT))
        assertEquals(draft, draft.withBit(mods.roleId, general, AccessBit.REACT, true))
    }

    @Test
    fun withBit_customWriteWhenOnlyTheDefaultSees_isAllowed() {
        val mods = role("1")
        val draft = SpaceDraft.of(details(defaultBits = mapOf(general to see), custom = arrayOf(mods)))

        val next = draft.withBit(mods.roleId, general, AccessBit.PIN, true)

        assertEquals(setOf(AccessBit.PIN), next.role(mods.roleId)!!.bits(general))
    }

    @Test
    fun withBit_customWriteWhenOnlyTheRoleSees_isAllowed() {
        val mods = role("1", mapOf(general to see))
        val draft = SpaceDraft.of(details(defaultBits = emptyMap(), custom = arrayOf(mods)))

        assertTrue(draft.bitEnabled(mods.roleId, general, AccessBit.WRITE))
    }

    @Test
    fun withBit_defaultSeeOff_clearsCustomBitsOfRolesThatDoNotSee() {
        val blind = role("1", mapOf(general to setOf(AccessBit.WRITE, AccessBit.PIN)))
        val seeing = role("3", mapOf(general to all))
        val draft = SpaceDraft.of(details(custom = arrayOf(blind, seeing)))

        val next = draft.withBit(defaultId, general, AccessBit.READ, false)

        assertEquals(emptySet(), next.role(blind.roleId)!!.bits(general))
        assertEquals(all, next.role(seeing.roleId)!!.bits(general))
    }

    @Test
    fun withBit_customSeeOffWhileDefaultSees_keepsItsOtherBits() {
        val mods = role("1", mapOf(general to all))
        val draft = SpaceDraft.of(details(custom = arrayOf(mods)))

        val next = draft.withBit(mods.roleId, general, AccessBit.READ, false)

        assertEquals(all - AccessBit.READ, next.role(mods.roleId)!!.bits(general))
    }

    @Test
    fun withBit_customSeeOffWhileDefaultIsBlind_clearsItsOtherBits() {
        val mods = role("1", mapOf(general to all))
        val draft = SpaceDraft.of(details(defaultBits = emptyMap(), custom = arrayOf(mods)))

        val next = draft.withBit(mods.roleId, general, AccessBit.READ, false)

        assertEquals(emptySet(), next.role(mods.roleId)!!.bits(general))
    }

    private val oldIcon = ProfileImage(FileId("a".repeat(64)), "image/png", 10L, null)

    private fun newPicture() = ProfileImageChange.Replace(
        PickedFile("p.jpg", "image/jpeg", FileSource.LocalPath(Path("/tmp/p.jpg")), keepCopy = true),
    )

    @Test
    fun diff_replacedPicture_isListedUnderItsKey() {
        val change = newPicture()

        val diff = SpaceDraft.of(details()).withMedia(SpaceMediaKeys.ICON, change).diff()

        assertEquals(mapOf(SpaceMediaKeys.ICON to change), diff.media)
        assertTrue(SpaceDraft.of(details()).withMedia(SpaceMediaKeys.ICON, change).dirty)
    }

    @Test
    fun diff_removedPicture_isListedOnlyWhenTheSpaceHasIt() {
        val has = SpaceDraft.of(details(media = mapOf(SpaceMediaKeys.ICON to oldIcon)))
            .withMedia(SpaceMediaKeys.ICON, ProfileImageChange.Remove)
        val hasNot = SpaceDraft.of(details()).withMedia(SpaceMediaKeys.ICON, ProfileImageChange.Remove)

        assertEquals(mapOf(SpaceMediaKeys.ICON to ProfileImageChange.Remove), has.diff().media)
        assertTrue(hasNot.diff().isEmpty)
    }

    @Test
    fun diff_pictureKeptAgain_isNotDirty() {
        val draft = SpaceDraft.of(details()).withMedia(SpaceMediaKeys.ICON, newPicture())
            .withMedia(SpaceMediaKeys.ICON, ProfileImageChange.Keep)

        assertFalse(draft.dirty)
    }

    @Test
    fun rebased_picturesWritten_dropThemFromTheDraftAndTheRemovedOnesFromTheBaseline() {
        val draft = SpaceDraft.of(details(media = mapOf(SpaceMediaKeys.BANNER to oldIcon)))
            .withMedia(SpaceMediaKeys.ICON, newPicture())
            .withMedia(SpaceMediaKeys.BANNER, ProfileImageChange.Remove)

        val rebased = draft.rebased(draft.diff(), emptyMap())

        assertTrue(rebased.diff().isEmpty)
        assertEquals(emptyMap(), rebased.baseline.media)
    }

    @Test
    fun rebased_iconWritten_keepsShowingTheWrittenFileWithoutBeingDirty() {
        val change = newPicture()
        val draft = SpaceDraft.of(details(media = mapOf(SpaceMediaKeys.ICON to oldIcon)))
            .withMedia(SpaceMediaKeys.ICON, change)

        val rebased = draft.rebased(draft.diff(), emptyMap())

        assertEquals(mapOf(SpaceMediaKeys.ICON to change.file.source), rebased.writtenMedia)
        assertFalse(rebased.dirty)
        assertTrue(rebased.diff().media.isEmpty())
    }

    @Test
    fun rebased_iconWrittenThenSavedAgain_writesNothingForIt() {
        val draft = SpaceDraft.of(details()).withMedia(SpaceMediaKeys.ICON, newPicture())
        val rebased = draft.rebased(draft.diff(), emptyMap()).withName("Renamed")

        assertTrue(rebased.diff().media.isEmpty())
        assertEquals(setOf(SpaceMetadataKeys.NAME), rebased.diff().space.keys)
    }

    @Test
    fun rebased_writtenIconThenRemoved_isListedAsRemoval() {
        val draft = SpaceDraft.of(details()).withMedia(SpaceMediaKeys.ICON, newPicture())
        val rebased = draft.rebased(draft.diff(), emptyMap()).withMedia(SpaceMediaKeys.ICON, ProfileImageChange.Remove)

        assertEquals(mapOf(SpaceMediaKeys.ICON to ProfileImageChange.Remove), rebased.diff().media)
    }

    @Test
    fun reset_afterWrittenIcon_keepsTheWrittenFile() {
        val draft = SpaceDraft.of(details()).withMedia(SpaceMediaKeys.ICON, newPicture())
        val rebased = draft.rebased(draft.diff(), emptyMap()).withName("Renamed")

        assertEquals(rebased.writtenMedia, rebased.reset().writtenMedia)
        assertFalse(rebased.reset().dirty)
    }

    @Test
    fun rebased_everythingWritten_leavesNothingToWrite() {
        val mods = role("5", mapOf(general to see), mapOf(SpaceMetadataKeys.NAME to "Mods"))
        val old = role("9", extra = mapOf(SpaceMetadataKeys.NAME to "Old"))
        val fresh = RoleId(Uuid.random())
        val members = listOf(member(bob, setOf(mods.roleId)), member(carol))
        val draft = SpaceDraft.of(details(custom = arrayOf(mods, old), members = members))
            .withName("Chess").withNewRole(fresh, "New").withBit(fresh, general, AccessBit.READ, true)
            .withHolder(fresh, carol, true).coloured(mods.roleId, "#E74C3C")
            .withBit(mods.roleId, lounge, AccessBit.READ, true).withHolder(mods.roleId, bob, false)
            .withoutRole(old.roleId)
        val real = RoleId(Uuid.random())

        val rebased = draft.rebased(draft.diff(), mapOf(fresh to real))

        assertTrue(rebased.diff().isEmpty)
        assertFalse(rebased.dirty)
        assertEquals(real, rebased.roles.first().roleId)
    }

    @Test
    fun rebased_createdButNothingElse_writesTheRestUnderTheCreatedId() {
        val fresh = RoleId(Uuid.random())
        val draft = SpaceDraft.of(details(members = listOf(member(carol)))).withName("Chess").withNewRole(fresh, "New")
            .withBit(fresh, general, AccessBit.READ, true).withHolder(fresh, carol, true)
        val written = draft.diff()
        val real = RoleId(Uuid.random())

        val rest =
            draft.rebased(written.copy(access = emptyList(), assigned = emptyList()), mapOf(fresh to real)).diff()

        assertTrue(rest.space.isEmpty())
        assertTrue(rest.created.isEmpty())
        assertTrue(rest.updated.isEmpty())
        assertEquals(listOf(AccessChange(real, general, see)), rest.access)
        assertEquals(listOf(RoleHolding(real, carol)), rest.assigned)
    }

    @Test
    fun withJoinPolicy_changed_isTheOnlyDiffEntry() {
        val draft = SpaceDraft.of(details()).withJoinPolicy(JoinPolicy.CLOSED)

        assertTrue(draft.dirty)
        assertEquals(JoinPolicy.CLOSED, draft.diff().joinPolicy)
        assertTrue(draft.diff().space.isEmpty())
    }

    @Test
    fun withJoinPolicy_backToTheBaseline_isNoChange() {
        val draft = SpaceDraft.of(details()).withJoinPolicy(JoinPolicy.CLOSED).withJoinPolicy(JoinPolicy.OPEN)

        assertFalse(draft.dirty)
        assertEquals(null, draft.diff().joinPolicy)
    }

    @Test
    fun rebased_joinPolicyWritten_movesTheBaselineAndLeavesNothingToWrite() {
        val draft = SpaceDraft.of(details()).withJoinPolicy(JoinPolicy.CLOSED)

        val rebased = draft.rebased(draft.diff(), emptyMap())

        assertEquals(JoinPolicy.CLOSED, rebased.baseline.joinPolicy)
        assertFalse(rebased.dirty)
    }
}
