package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.GENESIS_DEVICE
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.OTHER
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.OTHER_DEVICE
import org.yapyap.orchestrator.fold.global.FoldWorld.Companion.OWNER
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MetadataEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** What is specific to `UpdateAccountMetadata`; the replace rules are in [GlobalFoldReplacingEventTest]. */
class GlobalFoldAccountMetadataTest {

    private fun metadata(name: String) = update(entries = listOf(MetadataEntry("name", name)))

    private fun update(entries: List<MetadataEntry> = emptyList(), media: List<MediaEntry> = emptyList()) =
        GlobalEventPayload.UpdateAccountMetadata(entries, media)

    @Test
    fun metadata_illFormedUpdate_isVerifiedAndNotApplied() = runTest {
        val cases = mapOf(
            "duplicate key" to update(listOf(MetadataEntry("name", "Ada"), MetadataEntry("name", "Grace"))),
            "blank name" to update(listOf(MetadataEntry("name", "   "))),
            "null value" to update(listOf(MetadataEntry("bio", null))),
            "media with a null ref" to update(media = listOf(MediaEntry("avatar", null))),
        )
        for ((case, illFormed) in cases) {
            val world = FoldWorld.standard()
            val valid = world.append(GENESIS_DEVICE, metadata("Ada"))
            val bad = world.append(GENESIS_DEVICE, illFormed)
            val result = world.fold()
            assertEquals(valid, result.output.accounts.getValue(OWNER).metadataNodeId, case)
            assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(bad), case)
        }
    }

    @Test
    fun metadata_updateAfterAccountRemoval_isNotAppliedAndAccountIsAbsent() = runTest {
        val world = FoldWorld.standard()
        world.addOtherAccount()
        world.append(GENESIS_DEVICE, GlobalEventPayload.RemoveAccount(OTHER), account = OTHER)
        val update = world.append(OTHER_DEVICE, metadata("Grace"))
        val result = world.fold()
        assertFalse(result.output.accounts.containsKey(OTHER))
        // The carried tombstone voids the removed account's device add on the restart walk, so the
        // device no longer resolves: its later nodes wait PENDING, like any other kind.
        assertEquals(VerificationState.PENDING, result.verdicts.getValue(update))
    }

    @Test
    fun metadata_authoredByDeviceOfAnotherAccount_isNotAppliedToEither() = runTest {
        val world = FoldWorld.standard()
        world.addOtherAccount()
        val update = world.append(OTHER_DEVICE, metadata("Grace"), account = OWNER)
        val result = world.fold()
        assertNull(result.output.accounts.getValue(OWNER).metadataNodeId)
        assertNull(result.output.accounts.getValue(OTHER).metadataNodeId)
        assertEquals(VerificationState.VERIFIED, result.verdicts.getValue(update))
    }
}
