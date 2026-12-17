package org.yapyap.transport.tor.backend

/**
 * Backend-local onion publish state. Internal: the router folds this into
 * its `LocalTransportStatus`, so transport types stop at the router.
 */
internal enum class TorPublishState {
    PUBLISHING,
    PUBLISHED,
    DEGRADED,
}
