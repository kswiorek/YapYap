package org.yapyap

import android.content.Context
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * [FcmBridge] over Firebase Messaging, in Firebase's default app: only the default app's token changes reach
 * [YapFirebaseMessagingService.onNewToken] (P0).
 *
 * It uses FCM registration tokens, which firebase-messaging 25.1 deprecated for Firebase installation IDs. The ID
 * flow needs the `firebase_messaging_installation_id_enabled` manifest flag, which turns the token calls off, and a
 * gateway that sends to `message.fid`, which takes no token; the push spike ran the token flow only. Moving to it is a
 * change of the gateway's sender and this bridge together (docs/mobile/push-notifications.md, P6 Status).
 */
@Suppress("DEPRECATION")
class PlayFcmBridge(private val context: Context) : FcmBridge {
    override fun isAvailable(): Boolean =
        GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS

    override fun initialize(projectId: String, applicationId: String, apiKey: String, gcmSenderId: String) {
        val options = FirebaseOptions.Builder()
            .setProjectId(projectId)
            .setApplicationId(applicationId)
            .setApiKey(apiKey)
            .setGcmSenderId(gcmSenderId)
            .build()
        FirebaseApp.initializeApp(context, options)
    }

    override suspend fun token(): FcmToken = try {
        FcmToken.Issued(FirebaseMessaging.getInstance().token.await())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        FcmToken.Failed
    }

    override suspend fun deleteToken() {
        FirebaseMessaging.getInstance().deleteToken().await()
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { waiter ->
    addOnCompleteListener { task ->
        val failure = task.exception
        when {
            failure != null -> waiter.resumeWithException(failure)
            task.isCanceled -> waiter.cancel()
            else -> waiter.resume(task.result)
        }
    }
}
