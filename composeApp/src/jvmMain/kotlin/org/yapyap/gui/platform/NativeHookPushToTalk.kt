package org.yapyap.gui.platform

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.nativeKeyCode
import com.github.kwhat.jnativehook.GlobalScreen
import com.github.kwhat.jnativehook.keyboard.SwingKeyAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import java.awt.event.KeyEvent
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Push-to-talk through a global keyboard hook (JNativeHook: X11, Windows, macOS, where macOS asks for the
 * Accessibility permission): the key is ours, compared by its AWT key code, either side of a key with two. The hook
 * sees every key while it is in, so it is in only while [presses] is collected.
 */
class NativeHookPushToTalk : PushToTalkHook {
    override val systemTrigger: StateFlow<String?> = MutableStateFlow<String?>(null).asStateFlow()

    override val configurable: Boolean = false

    override fun presses(key: Long): Flow<Boolean> = callbackFlow {
        val wanted = Key(key).nativeKeyCode
        // The library logs every event at INFO through java.util.logging.
        Logger.getLogger(GlobalScreen::class.java.packageName).apply {
            level = Level.WARNING
            useParentHandlers = false
        }
        // Throws NativeHookException where it cannot hook (no X server, permission refused), or a link error where its
        // native library does not load.
        val hooked = try {
            GlobalScreen.registerNativeHook()
            true
        } catch (e: Exception) {
            false
        } catch (e: LinkageError) {
            false
        }
        if (!hooked) {
            close()
            return@callbackFlow
        }
        val listener = object : SwingKeyAdapter() {
            override fun keyPressed(keyEvent: KeyEvent) {
                if (keyEvent.keyCode == wanted) trySend(true)
            }

            override fun keyReleased(keyEvent: KeyEvent) {
                if (keyEvent.keyCode == wanted) trySend(false)
            }
        }
        GlobalScreen.addNativeKeyListener(listener)
        send(false)
        awaitClose {
            GlobalScreen.removeNativeKeyListener(listener)
            try {
                GlobalScreen.unregisterNativeHook()
            } catch (e: Exception) {
                // Already out; nothing holds the keyboard.
            }
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    override suspend fun configure(key: Long?) = Unit
}

/**
 * This desktop's push-to-talk hook: on Wayland the portal's global shortcuts (no app sees other windows' keys
 * there), falling back to the global hook, which on Wayland hears only XWayland windows; elsewhere the hook.
 */
fun desktopPushToTalkHook(): PushToTalkHook {
    val wayland = System.getenv("XDG_SESSION_TYPE").equals("wayland", ignoreCase = true) ||
            System.getenv("WAYLAND_DISPLAY") != null
    return (if (wayland) PortalPushToTalk.available() else null) ?: NativeHookPushToTalk()
}
