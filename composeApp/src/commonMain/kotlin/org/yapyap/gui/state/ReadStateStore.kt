package org.yapyap.gui.state

import org.yapyap.gui.session.YapSession
import org.yapyap.protocol.RoomId

/** Local read-state and drafts, backed by UiPreferences. */
class ReadStateStore(
    private val session: YapSession,
) {
    private val prefs get() = session.prefsController

    fun markRead(roomId: RoomId, atMillis: Long) {
        prefs.update { it.copy(lastReadAt = it.lastReadAt + (roomKey(roomId) to atMillis)) }
    }

    fun saveDraft(roomId: RoomId, text: String) {
        prefs.update { it.copy(drafts = it.drafts + (roomKey(roomId) to text)) }
    }
}
