package org.yapyap.gui.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.state.roomKey
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationAction
import platform.UserNotifications.UNNotificationActionOptionForeground
import platform.UserNotifications.UNNotificationCategory
import platform.UserNotifications.UNNotificationCategoryOptionNone
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationSound
import platform.UserNotifications.UNUserNotificationCenter
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_accept
import yapyap.composeapp.generated.resources.call_decline
import yapyap.composeapp.generated.resources.call_incoming_from

private const val CALL_CATEGORY = "call"
private const val CALL_NOTIFICATION = "call"

/**
 * iOS's side of calls outside the app: a notification that rings, with the answers as its actions ([IosNotifications]
 * hears them), and the call this device is in, which keeps the node running off screen ([org.yapyap.IosNodeLifecycle]).
 * It rings only while the node runs, so not on a phone whose app iOS has suspended.
 */
class IosCallSink : CallSink {
    private val _active = MutableStateFlow<ActiveCall?>(null)

    /** The call this device is in, as [inCall] last said. */
    val active: StateFlow<ActiveCall?> = _active.asStateFlow()

    private val ringing = MutableStateFlow<RingingCall?>(null)

    override fun ring(call: RingingCall?) {
        ringing.value = call
    }

    override fun inCall(call: ActiveCall?) {
        _active.value = call
    }

    /** Shows the ringing call until cancelled. */
    suspend fun showRinging(): Unit = ringing.collectLatest { call ->
        val center = UNUserNotificationCenter.currentNotificationCenter()
        if (call == null) {
            center.removePendingNotificationRequestsWithIdentifiers(listOf(CALL_NOTIFICATION))
            center.removeDeliveredNotificationsWithIdentifiers(listOf(CALL_NOTIFICATION))
            return@collectLatest
        }
        val answers = listOf(
            UNNotificationAction.actionWithIdentifier(
                CallAction.ANSWER.name, getString(Res.string.call_accept), UNNotificationActionOptionForeground,
            ),
            UNNotificationAction.actionWithIdentifier(CallAction.DECLINE.name, getString(Res.string.call_decline), 0u),
        )
        val category = UNNotificationCategory.categoryWithIdentifier(
            CALL_CATEGORY, answers, intentIdentifiers = emptyList<String>(), options = UNNotificationCategoryOptionNone,
        )
        val content = UNMutableNotificationContent().apply {
            setTitle(getString(Res.string.call_incoming_from, call.caller))
            setBody(call.roomTitle)
            setCategoryIdentifier(CALL_CATEGORY)
            setThreadIdentifier(roomKey(call.roomId))
            setUserInfo(mapOf<Any?, Any?>(ROOM_KEY to roomKey(call.roomId)))
            setSound(UNNotificationSound.defaultRingtoneSound)
        }
        center.setNotificationCategories(setOf(category))
        center.addNotificationRequest(UNNotificationRequest.requestWithIdentifier(CALL_NOTIFICATION, content, null), null)
    }
}

/** What the user can answer on a ringing call's notification; the name is the action's identifier. */
internal enum class CallAction { ANSWER, DECLINE }
