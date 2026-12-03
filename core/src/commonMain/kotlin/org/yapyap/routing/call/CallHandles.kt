package org.yapyap.routing.call

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.yapyap.protocol.PeerId
import org.yapyap.routing.router.CallHandle
import kotlin.uuid.Uuid

/**
 * The router's handles for sending devices: one random [CallHandle] per device, minted on first
 * use and kept for the router's lifetime. In memory only; a restart mints new handles, and presence
 * is rebuilt from announcements anyway (docs/av/design.md §4.3).
 */
internal class CallHandles {
    private val byDevice = MutableStateFlow<Map<PeerId, CallHandle>>(emptyMap())

    /** The handle for [device], minted when it has none yet. */
    fun handleOf(device: PeerId): CallHandle {
        // Handles are never removed, so the value read back is the one this call (or an earlier one) minted.
        byDevice.update { if (device in it) it else it + (device to CallHandle(Uuid.random())) }
        return byDevice.value.getValue(device)
    }

    /** The handle already minted for [device], or null when it never sent call presence. */
    fun existingHandleOf(device: PeerId): CallHandle? = byDevice.value[device]

    /** The device behind [handle], or null when this router never minted it. */
    fun deviceOf(handle: CallHandle): PeerId? = byDevice.value.entries.firstOrNull { it.value == handle }?.key
}
