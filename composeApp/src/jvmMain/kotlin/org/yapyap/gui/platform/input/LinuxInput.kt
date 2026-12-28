package org.yapyap.gui.platform.input

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusMemberName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.UInt64
import org.yapyap.gui.platform.hasService
import org.yapyap.gui.platform.sessionBus
import org.yapyap.gui.session.runGuarded
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

@DBusInterfaceName("org.gnome.Mutter.IdleMonitor")
interface MutterIdleMonitor : DBusInterface {
    @DBusMemberName("GetIdletime")
    fun idleTimeMillis(): UInt64
}

@DBusInterfaceName("org.freedesktop.ScreenSaver")
interface FreedesktopScreenSaver : DBusInterface {
    @DBusMemberName("GetActive")
    fun isActive(): Boolean

    /** KDE answers in milliseconds, and refuses on Wayland. */
    @DBusMemberName("GetSessionIdleTime")
    fun sessionIdleTime(): UInt32

    /** Keeps the screen on and unlocked until [unInhibit] gets the returned number, or the app leaves the bus. */
    @DBusMemberName("Inhibit")
    fun inhibit(app: String, reason: String): UInt32

    @DBusMemberName("UnInhibit")
    fun unInhibit(cookie: UInt32)

    class ActiveChanged(path: String, val active: Boolean) : DBusSignal(path, active)
}

@DBusInterfaceName("org.gnome.ScreenSaver")
interface GnomeScreenSaver : DBusInterface {
    @DBusMemberName("GetActive")
    fun isActive(): Boolean

    class ActiveChanged(path: String, val active: Boolean) : DBusSignal(path, active)
}

private const val MUTTER_BUS = "org.gnome.Mutter.IdleMonitor"
private const val MUTTER_OBJECT = "/org/gnome/Mutter/IdleMonitor/Core"
internal const val SCREEN_SAVER_BUS = "org.freedesktop.ScreenSaver"
internal const val SCREEN_SAVER_OBJECT = "/ScreenSaver"
private const val GNOME_SCREEN_SAVER_BUS = "org.gnome.ScreenSaver"
private const val GNOME_SCREEN_SAVER_OBJECT = "/org/gnome/ScreenSaver"

/** GNOME's idle time, over D-Bus. */
internal class GnomeIdle(private val config: InputConfig) : IdleSource {
    override suspend fun available(): Boolean = sessionBus?.hasService(MUTTER_BUS) == true

    override fun idle(after: Duration): Flow<Boolean> = polledIdle(after, config) {
        bus().getRemoteObject(MUTTER_BUS, MUTTER_OBJECT, MutterIdleMonitor::class.java).idleTimeMillis().toLong().milliseconds
    }
}

/** KDE's idle time on X11, over D-Bus; on Wayland it refuses and [WaylandIdle] serves. */
internal class KdeIdle(private val config: InputConfig) : IdleSource {
    override suspend fun available(): Boolean =
        System.getenv("XDG_CURRENT_DESKTOP").orEmpty().contains("KDE") &&
                sessionBus?.hasService(SCREEN_SAVER_BUS) == true && runGuarded { idleTime() }.isSuccess

    override fun idle(after: Duration): Flow<Boolean> = polledIdle(after, config, ::idleTime)

    private fun idleTime(): Duration =
        bus().getRemoteObject(SCREEN_SAVER_BUS, SCREEN_SAVER_OBJECT, FreedesktopScreenSaver::class.java)
            .sessionIdleTime().toLong().milliseconds
}

private fun bus(): DBusConnection = checkNotNull(sessionBus) { "no session bus" }

/**
 * Whether the screen is locked, as GNOME's screen saver or the freedesktop one (KDE and others) tells. Ends after one
 * "no" when neither runs, and fails when the one in use stops answering; collect it again to look for one again.
 */
internal fun screenSaverLocked(config: InputConfig): Flow<Boolean> = flow {
    val bus = sessionBus
    val states = when {
        bus == null -> flowOf(false)
        bus.hasService(GNOME_SCREEN_SAVER_BUS) -> signalledState(
            config,
            subscribe = { told -> bus.addSigHandler(GnomeScreenSaver.ActiveChanged::class.java) { told(it.active) } },
            ask = {
                bus.getRemoteObject(GNOME_SCREEN_SAVER_BUS, GNOME_SCREEN_SAVER_OBJECT, GnomeScreenSaver::class.java).isActive()
            },
        )

        bus.hasService(SCREEN_SAVER_BUS) -> signalledState(
            config,
            subscribe = { told -> bus.addSigHandler(FreedesktopScreenSaver.ActiveChanged::class.java) { told(it.active) } },
            ask = {
                bus.getRemoteObject(SCREEN_SAVER_BUS, SCREEN_SAVER_OBJECT, FreedesktopScreenSaver::class.java).isActive()
            },
        )

        else -> flowOf(false)
    }
    emitAll(states)
}

/**
 * A state that [subscribe] signals changes of, and that [ask] reads: at first, and now and then to see that it still
 * answers.
 */
internal fun signalledState(
    config: InputConfig,
    subscribe: (told: (Boolean) -> Unit) -> AutoCloseable,
    ask: () -> Boolean,
): Flow<Boolean> = channelFlow {
    val lock = Any()
    var signals = 0
    val subscription = subscribe { state ->
        synchronized(lock) {
            signals++
            trySend(state)
        }
    }
    try {
        while (true) {
            val before = synchronized(lock) { signals }
            val state = ask()
            // A signal meanwhile is newer than the answer.
            synchronized(lock) { if (signals == before) trySend(state) }
            delay(config.retryAfter)
        }
    } finally {
        runGuarded { subscription.close() }
    }
}.conflate()
