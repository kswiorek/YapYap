package org.yapyap.orchestrator.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.DeviceUse
import org.yapyap.orchestrator.NotifyMyPhone
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.read.ReadTracker
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.routing.router.OwnDevices
import org.yapyap.routing.router.Push

/**
 * Hands messages this desktop received over to the user's phones when the user is not here to see them
 * (docs/modules/mobile/push-notifications.md §5.3).
 *
 * A desktop that confirmed a message has taken responsibility for it, so its sender wakes no phone. The app says which
 * messages deserve an alert and whether somebody uses the computer; this decides by the `notifyMyPhone` setting, the
 * account's other desktops and what has been read since. Each message is handed over once per run. Any device but a
 * desktop says and hands over nothing.
 */
internal class PhoneHandover(
    private val ownDevices: OwnDevices,
    private val push: Push,
    private val readTracker: ReadTracker,
    private val config: StateFlow<OrchestratorConfig>,
    private val deviceUse: StateFlow<DeviceUse?>,
    private val localDeviceType: DeviceType,
) {
    private data class Situation(val active: Boolean, val activeElsewhere: Boolean, val setting: NotifyMyPhone) {
        fun logFields() = mapOf("active" to active, "activeElsewhere" to activeElsewhere, "setting" to setting)
    }

    /** The messages not handed over yet, by room, and those that were. Under [lock], which one handover holds. */
    private val waiting = HashMap<RoomId, MutableSet<MessageId>>()
    private val handedOver = HashSet<MessageId>()
    private val lock = Mutex()

    private var jobs: List<Job> = emptyList()

    fun start(scope: CoroutineScope) {
        if (jobs.isNotEmpty() || localDeviceType != DeviceType.DESKTOP) return
        val userActive = deviceUse.map(::isActive).filterNotNull().distinctUntilChanged()
        jobs = listOf(
            scope.launch {
                combine(
                    userActive,
                    ownDevices.activeElsewhere,
                    config,
                ) { active, elsewhere, config -> Situation(active, elsewhere, config.notifyMyPhone) }
                    .distinctUntilChanged()
                    .collect { follow(it) }
            },
            scope.launch {
                userActive.collect { active ->
                    // Read here, so not news on the phone.
                    if (!active) guard("Sending read state as the user goes away") { readTracker.sendOwed() }
                }
            },
        )
    }

    /** Hands over what is left when the user wants that at a quit; the caller waits for the wakes to be asked for. */
    suspend fun stop() {
        jobs.forEach { it.cancelAndJoin() }
        jobs = emptyList()
        if (userActive() == null || !config.value.handOverOnQuit) return
        if (!ownDevices.activeElsewhere.value || config.value.notifyMyPhone == NotifyMyPhone.ALWAYS) handOver()
    }

    /** Whether the user is active on this desktop; null on any other device, and until the app has said so. */
    private fun userActive(): Boolean? = if (localDeviceType == DeviceType.DESKTOP) isActive(deviceUse.value) else null

    private fun isActive(use: DeviceUse?): Boolean? = when (use) {
        null -> null
        DeviceUse.IN_USE -> true
        DeviceUse.IDLE, DeviceUse.LOCKED, DeviceUse.BACKGROUND -> false
    }

    /** The app found the unread [messages] of [roomId] worth an alert. */
    suspend fun onAlertable(roomId: RoomId, messages: Collection<MessageId>) {
        if (userActive() == null) return
        lock.withLock {
            val new = messages.filter { it !in handedOver }
            if (new.isNotEmpty()) waiting.getOrPut(roomId) { mutableSetOf() } += new
            guard("Forgetting messages read since") { forgetRead(roomId) }
        }
        val now = situation()
        if (wanted(now)) {
            handOver()
        } else {
            AppLog.info(
                LogComponent.ORCHESTRATOR,
                LogEvent.PHONE_HANDOVER,
                "Messages stay on this desktop for now",
                now.logFields() + ("messages" to messages.size),
            )
        }
    }

    /**
     * Drops what was read since from [waiting], which a setting may keep for the whole run: other rooms once nothing in
     * them is unread, and [roomId] when more wait than it has unread.
     */
    private suspend fun forgetRead(roomId: RoomId) {
        val unread = readTracker.unread.value ?: return
        waiting.keys.retainAll(unread.keys + roomId)
        val here = waiting[roomId] ?: return
        if (here.size > (unread[roomId]?.count ?: 0)) here.retainAll(readTracker.stillUnread(roomId, here))
    }

    private fun situation() =
        Situation(userActive() != false, ownDevices.activeElsewhere.value, config.value.notifyMyPhone)

    private suspend fun follow(now: Situation) {
        AppLog.info(
            LogComponent.ORCHESTRATOR,
            LogEvent.PHONE_HANDOVER,
            if (now.active) "The user is active on this desktop" else "The user is away from this desktop",
            now.logFields() + ("use" to deviceUse.value),
        )
        // With "always" the phones alert whatever the user does here, so nobody is to keep quiet on this account.
        ownDevices.setActive(now.active && now.setting != NotifyMyPhone.ALWAYS)
        if (wanted(now)) handOver()
    }

    private fun wanted(now: Situation): Boolean = when (now.setting) {
        NotifyMyPhone.WHEN_AWAY -> !now.active && !now.activeElsewhere
        NotifyMyPhone.ALWAYS -> true
        NotifyMyPhone.WHEN_OFF -> false
    }

    private suspend fun handOver() = guard("Handing messages over to the phones") {
        lock.withLock {
            val unread = waiting.flatMap { (room, messages) -> readTracker.stillUnread(room, messages) }
            waiting.clear()
            if (unread.isEmpty()) return@withLock
            handedOver += unread
            AppLog.info(
                LogComponent.ORCHESTRATOR,
                LogEvent.PHONE_HANDOVER,
                "Handing messages over to the user's phones",
                mapOf("messages" to unread.size),
            )
            push.wakePhones(unread)
        }
    }

    private suspend fun guard(what: String, block: suspend () -> Unit) {
        guarded(LogComponent.ORCHESTRATOR, LogEvent.PUSH_WAKE_FAILED, "$what failed") { block() }
    }
}
