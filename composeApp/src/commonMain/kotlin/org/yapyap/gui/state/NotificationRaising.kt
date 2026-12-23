package org.yapyap.gui.state

import org.yapyap.gui.prefs.NotificationPrefs
import org.yapyap.gui.session.NotificationKind
import org.yapyap.gui.session.NotificationSink
import org.yapyap.gui.session.NotificationSound
import org.yapyap.protocol.RoomId

/** Whether a notification may be raised now: desktop notifications are on, and the window has no focus unless "notify when focused" is on. */
fun notificationsAllowed(notifications: NotificationPrefs, windowFocused: Boolean): Boolean =
    notifications.desktopNotifications && (!windowFocused || notifications.notifyWhenFocused)

/**
 * Raises a notification of [kind] for [room], with the sound if [notifications] wants one; without it the notification is
 * silent. With [alert] false an update in an already-alerted burst stays silent and plays no sound.
 */
fun raiseNotification(
    sink: NotificationSink,
    sound: NotificationSound,
    notifications: NotificationPrefs,
    kind: NotificationKind,
    room: RoomId,
    title: String,
    body: String,
    alert: Boolean = true,
) {
    // Requested before the notification is raised, so the sound is already requested when its text is seen.
    if (alert && notifications.sound) sound.play()
    sink.notify(kind, room, title, body, silent = !alert || !notifications.sound)
}
