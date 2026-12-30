package org.yapyap.gui.session

import android.bluetooth.BluetoothDevice
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import org.yapyap.YapYapApplication
import org.yapyap.composeapp.R
import org.yapyap.media.AudioRoute
import org.yapyap.media.CallAudioRouter
import org.yapyap.media.CallOutput
import org.yapyap.protocol.RoomId
import kotlin.uuid.Uuid

/**
 * The self-managed Telecom account: the ringing call and the active call go to Telecom, so a headset, car or
 * cellular call reaches the existing session operations (answer, decline, hang up, hold). The ringing notification
 * stays the app's own full-screen UI, as a self-managed calling app must provide; the audio mode, focus and proximity
 * lock stay in [org.yapyap.media.AndroidMediaNative], while the output the user picks reaches the call here
 * ([CallAudioRouter]): Telecom's route wins over the app's own. Telecom calls and state transitions run on the main
 * thread; hold requests run one at a time in order on a single consumer.
 */
internal object AndroidTelecom : CallAudioRouter {
    private const val TAG = "YapYapTelecom"
    private const val EXTRA_ROOM_ID = "org.yapyap.call.ROOM_ID"
    private const val ACCOUNT_ID = "yapyap"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val holdLock = Any()
    private val holdRequests = Channel<Pair<RoomId, Boolean>>(Channel.UNLIMITED)

    private var initialized = false
    private lateinit var context: Context
    private lateinit var telecom: TelecomManager
    private lateinit var handle: PhoneAccountHandle
    private var connection: YapCallConnection? = null
    private var output: CallOutput? = null
    private var activeCall: ActiveCall? = null
    private var pendingRinging: RingingCall? = null
    private var holdConsumer: Job? = null
    private var heldByTelecom = false
    private var mutedBeforeHold = false
    private var deafenedBeforeHold = false

    private val app: YapYapApplication get() = context as YapYapApplication

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    @Suppress("DEPRECATION") // Self-managed PhoneAccount is the chosen no-extra-library path (docs/modules/mobile/plan.md Phase E).
    fun init(context: Context) = onMain {
        if (initialized) return@onMain
        this.context = context.applicationContext
        telecom = this.context.getSystemService(TelecomManager::class.java)
        handle = PhoneAccountHandle(ComponentName(this.context, YapTelecomService::class.java), ACCOUNT_ID)
        initialized = true
        val account = PhoneAccount.builder(handle, this.context.getString(R.string.telecom_account_label))
            .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
            .setShortDescription(this.context.getString(R.string.telecom_account_description))
            .setSupportedUriSchemes(listOf("tel"))
            .build()
        runCatching { telecom.registerPhoneAccount(account) }
            .onFailure { Log.w(TAG, "Could not register the YapYap phone account", it) }
    }

    override fun play(output: CallOutput?) = onMain {
        this.output = output
        connection?.play(output)
    }

    fun ring(call: RingingCall?) = onMain {
        if (!initialized) return@onMain
        val stop = if (call == null) {
            pendingRinging = null
            connection?.takeIf { it.ringing && activeCall == null }?.also { connection = null }
        } else {
            pendingRinging = call
            connection?.takeIf { it.ringing }?.also { connection = null }
        }
        stop?.stopFromApp(DisconnectCause.CANCELED)
        if (call == null) return@onMain
        val extras = extras(call.roomId)
        val request = Bundle().apply {
            putAll(extras)
            putBundle(TelecomManager.EXTRA_INCOMING_CALL_EXTRAS, extras)
        }
        runCatching { telecom.addNewIncomingCall(handle, request) }
            .onFailure {
                if (pendingRinging?.roomId == call.roomId) pendingRinging = null
                Log.w(TAG, "Could not add the incoming YapYap call to Telecom", it)
            }
    }

    fun inCall(call: ActiveCall?) = onMain {
        if (!initialized) return@onMain
        activeCall = call
        val current = connection
        if (call == null) {
            pendingRinging = null
            if (current != null && !current.ringing) {
                connection = null
                current.stopFromApp(DisconnectCause.LOCAL)
            }
            synchronized(holdLock) { resetHoldLocked() }
            return@onMain
        }
        pendingRinging = null
        if (current != null && current.roomId == call.roomId) {
            if (current.ringing) current.startActive()
            return@onMain
        }
        if (current != null) {
            connection = null
            current.stopFromApp(DisconnectCause.LOCAL)
            synchronized(holdLock) { resetHoldLocked() }
        }
        placeOutgoing(call)
    }

    private fun placeOutgoing(call: ActiveCall) {
        val callExtras = extras(call.roomId)
        val extras = Bundle().apply {
            putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, callExtras)
            putAll(callExtras)
        }
        runCatching { telecom.placeCall(Uri.fromParts("tel", "yapyap", null), extras) }
            .onFailure { Log.w(TAG, "Could not place the YapYap call through Telecom", it) }
    }

    private fun extras(roomId: RoomId): Bundle = Bundle().apply {
        putString(EXTRA_ROOM_ID, roomId.value.toString())
    }

    /** Called by [YapTelecomService] on the main thread when Telecom creates an incoming connection. */
    fun createIncomingConnection(request: ConnectionRequest?): Connection {
        val extras = request?.extras?.let(::extractExtras)
        val roomId = extras?.let(::roomIdOf)
            ?: return Connection.createFailedConnection(DisconnectCause(DisconnectCause.ERROR))
        val ringing = pendingRinging
        if (!initialized || ringing?.roomId != roomId || activeCall != null) {
            return Connection.createFailedConnection(DisconnectCause(DisconnectCause.CANCELED))
        }
        pendingRinging = null
        val call = YapCallConnection(roomId, ringing.roomTitle, output)
        connection = call
        synchronized(holdLock) { resetHoldLocked() }
        call.startRinging()
        return call
    }

    /** Called by [YapTelecomService] on the main thread when Telecom creates an outgoing connection. */
    fun createOutgoingConnection(request: ConnectionRequest?): Connection {
        val extras = request?.extras?.let(::extractExtras)
        val roomId = extras?.let(::roomIdOf) ?: activeCall?.roomId
            ?: return Connection.createFailedConnection(DisconnectCause(DisconnectCause.ERROR))
        if (!initialized) return Connection.createFailedConnection(DisconnectCause(DisconnectCause.ERROR))
        val call = YapCallConnection(roomId, activeCall?.takeIf { it.roomId == roomId }?.roomTitle, output)
        connection = call
        synchronized(holdLock) { resetHoldLocked() }
        call.startActive()
        return call
    }

    fun incomingFailed() = onMain {
        pendingRinging = null
        if (connection?.ringing == true) connection = null
    }

    fun outgoingFailed() = onMain {
        if (connection != null && activeCall == null) connection = null
    }

    private fun extractExtras(extras: Bundle): Bundle =
        extras.getBundle(TelecomManager.EXTRA_INCOMING_CALL_EXTRAS)
            ?: extras.getBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS)
            ?: extras

    private fun roomIdOf(extras: Bundle): RoomId? =
        extras.getString(EXTRA_ROOM_ID)?.let { runCatching { RoomId(Uuid.parse(it)) }.getOrNull() }

    fun answered(roomId: RoomId) = onMain {
        if (!initialized) return@onMain
        pendingRinging = null
        val session = app.session
        session.answerCall(roomId)
        bringToFront()
    }

    fun rejected(roomId: RoomId) = onMain {
        if (!initialized) return@onMain
        pendingRinging = null
        connection = null
        synchronized(holdLock) { resetHoldLocked() }
        val session = app.session
        app.calls.stopRinging()
        session.declineCall(roomId)
    }

    fun disconnected(call: YapCallConnection, wasRinging: Boolean) = onMain {
        if (!initialized) return@onMain
        if (connection === call) connection = null
        pendingRinging = null
        synchronized(holdLock) { resetHoldLocked() }
        val session = app.session
        if (wasRinging) {
            app.calls.stopRinging()
            session.declineCall(call.roomId)
            return@onMain
        }
        val calls = session.orchestrator?.runtime()?.calls
        if (calls?.current?.value?.roomId == call.roomId) {
            session.scope.launch {
                runGuarded {
                    if (calls.current.value?.roomId == call.roomId) calls.leave()
                }
            }
        }
    }

    fun hold(roomId: RoomId, hold: Boolean) = onMain {
        if (!initialized) return@onMain
        val session = app.session
        if (holdConsumer?.isActive != true) {
            holdConsumer = session.scope.launch {
                for ((id, want) in holdRequests) {
                    withContext(Dispatchers.Main.immediate) {
                        if (initialized) applyHold(session, id, want)
                    }
                }
            }
        }
        holdRequests.trySend(roomId to hold)
    }

    private suspend fun applyHold(session: YapSession, roomId: RoomId, hold: Boolean) {
        runGuarded {
            val calls = session.orchestrator?.runtime()?.calls
            val self = calls?.current?.value?.takeIf { it.roomId == roomId }?.self
            if (self == null) {
                synchronized(holdLock) { resetHoldLocked() }
                return@runGuarded
            }
            if (hold) {
                synchronized(holdLock) {
                    if (!heldByTelecom) {
                        heldByTelecom = true
                        mutedBeforeHold = self.muted
                        deafenedBeforeHold = self.deafened
                    }
                }
                calls.setMuted(true)
                calls.setDeafened(true)
            } else {
                val restore = synchronized(holdLock) {
                    if (!heldByTelecom) return@synchronized null
                    heldByTelecom = false
                    mutedBeforeHold to deafenedBeforeHold
                } ?: return@runGuarded
                calls.setMuted(restore.first)
                calls.setDeafened(restore.second)
            }
        }
    }

    private fun resetHoldLocked() {
        heldByTelecom = false
        mutedBeforeHold = false
        deafenedBeforeHold = false
    }

    private fun bringToFront() {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching { context.startActivity(launch) }
            .onFailure { Log.w(TAG, "Could not bring YapYap to the front for the call", it) }
    }
}

/**
 * One self-managed Telecom connection for a YapYap call, mapping Telecom's actions to the session's. It plays on
 * [output], null for the route Telecom picks.
 */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION") // The call endpoints that replace the audio routes exist only from Android 14.
internal class YapCallConnection(
    val roomId: RoomId,
    title: String?,
    private var output: CallOutput?,
) : Connection() {
    var ringing = false
        private set

    /**
     * Whether the call still has to get to [output]: it was not active, Telecom had not said what there is, or Telecom
     * went by a choice of its own instead, as it may while a call starts.
     */
    private var routePending = output != null

    init {
        setConnectionProperties(PROPERTY_SELF_MANAGED)
        setConnectionCapabilities(CAPABILITY_HOLD or CAPABILITY_SUPPORT_HOLD)
        title?.takeIf { it.isNotBlank() }?.let {
            setCallerDisplayName(it, TelecomManager.PRESENTATION_ALLOWED)
        }
    }

    fun startRinging() {
        ringing = true
        setRinging()
    }

    fun startActive() {
        ringing = false
        setActive()
        route()
    }

    /** Moves the call to [output]; one still ringing goes there when answered. */
    fun play(output: CallOutput?) {
        this.output = output
        routePending = true
        route()
    }

    override fun onCallAudioStateChanged(state: CallAudioState) {
        // Once there, the call is Telecom's to move, as when a headset is plugged in.
        if (!ringing && output?.telecomRoute == state.route) routePending = false
        route()
    }

    private fun route() {
        val audio = callAudioState ?: return
        if (!routePending || ringing) return
        val output = output
        if (audio.route == output?.telecomRoute || output == null) routePending = false
        val bluetooth = audio.supportedBluetoothDevices
        fun offers(route: Int) = audio.supportedRouteMask and route != 0
        when (output?.route) {
            AudioRoute.EARPIECE, AudioRoute.LOUDSPEAKER, AudioRoute.HEADSET -> setAudioRoute(output.telecomRoute)
            AudioRoute.BLUETOOTH -> {
                val device = bluetooth.firstOrNull { it.isAt(output.address) } ?: bluetooth.singleOrNull()
                if (device != null) requestBluetoothAudio(device) else setAudioRoute(CallAudioState.ROUTE_BLUETOOTH)
            }

            null -> setAudioRoute(
                when {
                    offers(CallAudioState.ROUTE_BLUETOOTH) -> CallAudioState.ROUTE_BLUETOOTH
                    offers(CallAudioState.ROUTE_WIRED_OR_EARPIECE) -> CallAudioState.ROUTE_WIRED_OR_EARPIECE
                    else -> CallAudioState.ROUTE_SPEAKER
                },
            )
        }
    }

    private val CallOutput.telecomRoute: Int
        get() = when (route) {
            AudioRoute.EARPIECE -> CallAudioState.ROUTE_EARPIECE
            AudioRoute.LOUDSPEAKER -> CallAudioState.ROUTE_SPEAKER
            AudioRoute.HEADSET -> CallAudioState.ROUTE_WIRED_HEADSET
            AudioRoute.BLUETOOTH -> CallAudioState.ROUTE_BLUETOOTH
        }

    /** Android hides all but the last two bytes of an address from some callers. */
    private fun BluetoothDevice.isAt(wanted: String?): Boolean =
        wanted != null && address.takeLast(VISIBLE_ADDRESS).equals(wanted.takeLast(VISIBLE_ADDRESS), ignoreCase = true)

    fun stopFromApp(cause: Int) {
        if (state == STATE_DISCONNECTED) return
        ringing = false
        setDisconnected(DisconnectCause(cause))
        destroy()
    }

    override fun onAnswer() {
        AndroidTelecom.answered(roomId)
        startActive()
    }

    override fun onReject() {
        ringing = false
        AndroidTelecom.rejected(roomId)
        setDisconnected(DisconnectCause(DisconnectCause.REJECTED))
        destroy()
    }

    override fun onDisconnect() {
        val wasRinging = ringing
        ringing = false
        AndroidTelecom.disconnected(this, wasRinging)
        setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
        destroy()
    }

    override fun onHold() {
        setOnHold()
        AndroidTelecom.hold(roomId, true)
    }

    override fun onUnhold() {
        setActive()
        AndroidTelecom.hold(roomId, false)
    }

    override fun onShowIncomingCallUi() {
        // AndroidCallSink's full-screen ringing notification is the incoming-call UI a self-managed app provides.
    }

    private companion object {
        /** The length of an address's last two bytes, as "AB:CD". */
        const val VISIBLE_ADDRESS = 5
    }
}
