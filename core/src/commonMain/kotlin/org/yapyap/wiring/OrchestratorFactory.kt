package org.yapyap.wiring

import org.yapyap.orchestrator.Orchestrator

/**
 * The GUI's entry point to the core: builds the [Orchestrator] for one data directory. Each platform's class declares
 * its own constructor, taking what that platform needs (an Android `Context`, the desktop's run options); the GUI's
 * platform entry point builds it and hands it on.
 */
public expect class OrchestratorFactory {
    public fun create(): Orchestrator
}

/**
 * Selects loopback stand-ins for the real network backends.
 *
 * Test/dev only: a loopback transport keeps the full encode/decode, routing, and E2EE
 * path intact but provides no anonymity and no transport-layer authenticity. Anything
 * above the transport (signatures, E2EE) still verifies exactly as in production.
 *
 * The GUI may pass this to [OrchestratorFactory] for local testing; production defaults
 * to [NONE].
 */
public enum class LoopbackTransport {
    /** Real backends (Tor + WebRTC). */
    NONE,

    /** Loopback Tor backend (localhost TCP); real WebRTC backend. */
    TOR,

    /** Real Tor backend; loopback WebRTC — not yet implemented. */
    WEBRTC,

    /** Loopback for both transports — WebRTC side not yet implemented. */
    ALL,
}
