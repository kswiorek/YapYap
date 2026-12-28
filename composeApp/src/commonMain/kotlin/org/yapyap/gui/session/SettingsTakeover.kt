package org.yapyap.gui.session

import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.settings.AccountSettingsService

/**
 * Gives the core the account settings an older version kept in this device's preferences, once: they are cleared as soon
 * as the core has them (docs/modules/self-room.md).
 */
internal class SettingsTakeover(
    private val settings: AccountSettingsService,
    private val prefs: UiPreferencesController,
) {
    /** True when nothing is left to take over; false when the core could not take it yet. */
    suspend fun run(): Boolean {
        val old = prefs.prefs.value.oldAccountSettings() ?: return true
        if (runGuarded { settings.takeOver(old) }.getOrNull() != Outcome.Published) return false
        prefs.update { it.withoutOldAccountSettings() }
        return true
    }
}
