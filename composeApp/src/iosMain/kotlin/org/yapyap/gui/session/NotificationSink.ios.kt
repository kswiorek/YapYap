package org.yapyap.gui.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.yapyap.gui.state.roomKey
import org.yapyap.protocol.RoomId
import platform.UIKit.UIApplication
import platform.UserNotifications.UNAuthorizationOptionAlert
import platform.UserNotifications.UNAuthorizationOptionBadge
import platform.UserNotifications.UNAuthorizationOptionSound
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotification
import platform.UserNotifications.UNNotificationPresentationOptionBanner
import platform.UserNotifications.UNNotificationPresentationOptionList
import platform.UserNotifications.UNNotificationPresentationOptionSound
import platform.UserNotifications.UNNotificationPresentationOptions
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationResponse
import platform.UserNotifications.UNNotificationSound
import platform.UserNotifications.UNUserNotificationCenter
import platform.UserNotifications.UNUserNotificationCenterDelegateProtocol
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.uuid.Uuid

/** The room a notification is about, in its user info. */
internal const val ROOM_KEY = "room"

actual fun platformNotificationSink(): NotificationSink = IosNotificationSink()

/**
 * iOS's local notifications, one per room and kind: the next one replaces it, and they group by room. They show while
 * the node runs, which off screen is seldom. Tapping one opens the app on its room ([IosNotifications]). Without
 * the user's permission iOS shows nothing.
 */
class IosNotificationSink : NotificationSink {
    override fun notify(kind: NotificationKind, roomId: RoomId, content: NotificationContent) {
        // UIApplication answers only on the main thread.
        dispatch_async(dispatch_get_main_queue()) {
            val locked = !UIApplication.sharedApplication.protectedDataAvailable
            val notification = UNMutableNotificationContent().apply {
                setTitle(content.title)
                setBody(content.lockedBody?.takeIf { locked } ?: content.body)
                setThreadIdentifier(roomKey(roomId))
                setUserInfo(mapOf<Any?, Any?>(ROOM_KEY to roomKey(roomId)))
                if (!content.silent) setSound(UNNotificationSound.defaultSound)
            }
            val request = UNNotificationRequest.requestWithIdentifier(identifier(kind, roomId), notification, null)
            UNUserNotificationCenter.currentNotificationCenter().addNotificationRequest(request, null)
        }
    }

    override fun clear(kind: NotificationKind, roomId: RoomId) =
        UNUserNotificationCenter.currentNotificationCenter()
            .removeDeliveredNotificationsWithIdentifiers(listOf(identifier(kind, roomId)))

    private fun identifier(kind: NotificationKind, roomId: RoomId) = "$kind/${roomKey(roomId)}"
}

/** The notifications' permission, and what a tap on one does. */
object IosNotifications {
    // The system holds its delegate weakly.
    private var delegate: Delegate? = null

    /**
     * Opens the room of a tapped notification in [session], and answers or declines its call; call it before the app has
     * finished launching.
     */
    fun listen(session: YapSession) {
        val listening = Delegate(session)
        delegate = listening
        UNUserNotificationCenter.currentNotificationCenter().delegate = listening
    }

    /** Asks for the permission; the system shows its question once, and later calls change nothing. */
    fun askOnce() {
        UNUserNotificationCenter.currentNotificationCenter().requestAuthorizationWithOptions(
            UNAuthorizationOptionAlert or UNAuthorizationOptionSound or UNAuthorizationOptionBadge,
        ) { _, _ -> }
    }

    private class Delegate(private val session: YapSession) : NSObject(), UNUserNotificationCenterDelegateProtocol {
        /** The notifiers stay quiet about what the user is looking at, so what they do report shows on screen too. */
        override fun userNotificationCenter(
            center: UNUserNotificationCenter,
            willPresentNotification: UNNotification,
            withCompletionHandler: (UNNotificationPresentationOptions) -> Unit,
        ) = withCompletionHandler(
            UNNotificationPresentationOptionBanner or UNNotificationPresentationOptionList or
                    UNNotificationPresentationOptionSound,
        )

        override fun userNotificationCenter(
            center: UNUserNotificationCenter,
            didReceiveNotificationResponse: UNNotificationResponse,
            withCompletionHandler: () -> Unit,
        ) {
            val room = didReceiveNotificationResponse.notification.request.content.userInfo[ROOM_KEY] as? String
            val roomId = room?.let { runCatching { RoomId(Uuid.parse(it)) }.getOrNull() }
            val action = CallAction.entries.firstOrNull { it.name == didReceiveNotificationResponse.actionIdentifier }
            session.scope.launch(Dispatchers.Main) {
                if (roomId == null) return@launch
                when (action) {
                    CallAction.ANSWER -> session.answerCall(roomId)
                    CallAction.DECLINE -> session.declineCall(roomId)
                    null -> session.openRoom(roomId)
                }
            }
            withCompletionHandler()
        }
    }
}
