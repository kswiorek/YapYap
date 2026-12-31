package org.yapyap.gui.state

import org.yapyap.gui.prefs.NotificationPrefs
import org.yapyap.gui.session.ConversationContent
import org.yapyap.gui.session.NotificationContent
import org.yapyap.gui.session.NotificationKind
import org.yapyap.gui.session.NotificationSink
import org.yapyap.gui.session.NotificationSound
import org.yapyap.protocol.RoomId

/**
 * Whether a notification may be raised now: desktop notifications are on without "do not disturb", and nobody watches
 * the window ([org.yapyap.gui.session.YapSession.watched]) unless "notify when focused" is on.
 */
fun notificationsAllowed(notifications: NotificationPrefs, watched: Boolean): Boolean =
    notifications.desktopNotifications && !notifications.doNotDisturb && (!watched || notifications.notifyWhenFocused)

/**
 * Raises a notification of [kind] showing [title] and [body] for [room], with the sound if [notifications] wants one;
 * without it the notification is silent. With [alert] false an update in an already-alerted burst stays silent and plays
 * no sound.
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
    lockedBody: String? = null,
    conversation: ConversationContent? = null,
) {
    // Requested before the notification is raised, so the sound is already requested when its text is seen.
    if (alert && notifications.sound) sound.play()
    val silent = !alert || !notifications.sound
    sink.notify(kind, room, NotificationContent(title, body, lockedBody, silent, update = !alert, conversation))
}
