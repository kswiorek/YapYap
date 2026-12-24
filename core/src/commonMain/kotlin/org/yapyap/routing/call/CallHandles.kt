package org.yapyap.routing.call

import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized
import org.yapyap.protocol.PeerId
import org.yapyap.routing.router.CallHandle
import kotlin.uuid.Uuid

/**
 * The router's handles for sending devices: one random [CallHandle] per device, minted on first
 * use and kept for the router's lifetime. In memory only; a restart mints new handles, and presence
 * is rebuilt from announcements anyway (docs/modules/av/design.md §4.3).
 */
@OptIn(InternalCoroutinesApi::class)
internal class CallHandles {
    private val lock = SynchronizedObject()

    // Both directions of the same one-to-one mapping, so a handle and a device each resolve in O(1).
    private val byDevice = mutableMapOf<PeerId, CallHandle>()
    private val byHandle = mutableMapOf<CallHandle, PeerId>()

    /** The handle for [device], minted when it has none yet. */
    fun handleOf(device: PeerId): CallHandle = synchronized(lock) {
        byDevice[device] ?: CallHandle(Uuid.random()).also { handle ->
            byDevice[device] = handle
            byHandle[handle] = device
        }
    }

    /** The handle already minted for [device], or null when it never sent call presence. */
    fun existingHandleOf(device: PeerId): CallHandle? = synchronized(lock) { byDevice[device] }

    /** The device behind [handle], or null when this router never minted it. */
    fun deviceOf(handle: CallHandle): PeerId? = synchronized(lock) { byHandle[handle] }
}
