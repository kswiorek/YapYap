package org.yapyap.orchestrator.space

import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccessBits
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.envelopes.SettingEntry
import org.yapyap.protocol.envelopes.SettingKeys

/** The registered room settings as the events carry them. */
internal object RoomSettingEntries {
    /** `defaultBits` holds the bits beyond `READ`, which membership itself implies. */
    fun defaultBits(bits: Set<AccessBit>): SettingEntry =
        SettingEntry(SettingKeys.DEFAULT_BITS, AccessBits.of(bits - AccessBit.READ).toHex())

    fun joinPolicy(policy: JoinPolicy): SettingEntry = SettingEntry(
        SettingKeys.JOIN_POLICY,
        if (policy == JoinPolicy.OPEN) SettingKeys.JOIN_POLICY_OPEN else SettingKeys.JOIN_POLICY_CLOSED,
    )

    /** An unarchive removes the key. */
    fun archived(archived: Boolean): SettingEntry =
        SettingEntry(SettingKeys.ARCHIVED, if (archived) SettingKeys.ARCHIVED_TRUE else null)
}
