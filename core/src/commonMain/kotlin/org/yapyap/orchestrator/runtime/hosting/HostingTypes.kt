package org.yapyap.orchestrator.runtime.hosting

import org.yapyap.protocol.envelopes.FcmClientConfig

// The hosting runtime's vocabulary (docs/modules/headless/plan.md §9).

/** The services this device hosts; null for one that isn't set up. */
public data class HostedServicesView(val iceServer: HostedIceServer?, val pushGateway: FcmClientConfig?)

/**
 * A STUN or TURN server: its `stun:`, `turn:` or `turns:` [urls], and the username and credential a TURN server needs.
 * Every member of the network can read all of it.
 */
public data class HostedIceServer(val urls: List<String>, val username: String?, val credential: String?) {
    /** Leaves out the credential. */
    override fun toString(): String = "HostedIceServer(urls=$urls)"
}

/** Why a service was not set up or removed. */
public sealed interface HostingRefusal {
    /** `services.toml` holds something that can't be read, which writing would lose. Its owner mends or deletes it. */
    public data object FileUnreadable : HostingRefusal

    /** No url, one that isn't a STUN or TURN url, or a TURN server without its username or credential. */
    public data object InvalidIceServer : HostingRefusal

    /** The service-account key file is not one Google issues: not JSON, a field missing, or an unusable key. */
    public data object InvalidServiceAccountJson : HostingRefusal

    /**
     * Google won't let the key push for the project. A key of another project works only once the project's owner gave
     * its service account the "Firebase Cloud Messaging API Admin" role.
     */
    public data object AccessDenied : HostingRefusal

    /** Google couldn't be asked whether the key may push for the project; try again. */
    public data object AccessNotChecked : HostingRefusal
}
