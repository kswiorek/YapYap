package org.yapyap.wiring

/**
 * Relations between two layers' config values. A layer's config checks its own values in its
 * `init`; it can't see another layer's, so every relation that spans two layers lives here.
 * [ConfigStore] refuses a settings change that breaks one, and drops an override that breaks one
 * when loading.
 */
internal object ConfigInvariants {

    /** What [config] breaks, one message per broken relation; empty when it holds. */
    fun violations(config: RuntimeConfig): List<String> = buildList {
        val router = config.router
        val crypto = config.crypto
        val orchestrator = config.orchestrator

        // Content lives as long as its first hop set and no hop extends it, so ratchet content
        // arriving at the end of its lifetime must still decrypt (docs/envelope-redesign.md §2):
        // a relayed message, and a seal carried by a late relay forward.
        if (router.binaryEnvelopeLifetime >= crypto.supersededSessionRetention) {
            add(
                "Envelope lifetime (${router.binaryEnvelopeLifetime}) must be shorter than the superseded " +
                        "session retention (${crypto.supersededSessionRetention})",
            )
        }
        if (router.fileTransferTtl >= crypto.supersededSessionRetention) {
            add(
                "File transfer TTL (${router.fileTransferTtl}) must be shorter than the superseded " +
                        "session retention (${crypto.supersededSessionRetention})",
            )
        }

        // A retired signed prekey must outlive every first flight and file OFFER sealed against
        // it by a peer that had not yet folded the rotation (docs/e2ee.md "SPK rotation").
        if (router.binaryEnvelopeLifetime >= crypto.retiredSignedPreKeyRetention) {
            add(
                "Envelope lifetime (${router.binaryEnvelopeLifetime}) must be shorter than the retired " +
                        "signed prekey retention (${crypto.retiredSignedPreKeyRetention})",
            )
        }
        if (router.fileTransferTtl >= crypto.retiredSignedPreKeyRetention) {
            add(
                "File transfer TTL (${router.fileTransferTtl}) must be shorter than the retired " +
                        "signed prekey retention (${crypto.retiredSignedPreKeyRetention})",
            )
        }

        // A signal is sealed like a message, so the same two hold for one that arrives late.
        if (router.signalLifetime >= crypto.supersededSessionRetention) {
            add(
                "Link signal lifetime (${router.signalLifetime}) must be shorter than the superseded " +
                        "session retention (${crypto.supersededSessionRetention})",
            )
        }
        if (router.signalLifetime >= crypto.retiredSignedPreKeyRetention) {
            add(
                "Link signal lifetime (${router.signalLifetime}) must be shorter than the retired " +
                        "signed prekey retention (${crypto.retiredSignedPreKeyRetention})",
            )
        }

        // The push keeps up to maxInFlightChunks chunks in flight; staging must hold a full
        // window that arrives out of order, or a reordered window can never land.
        val window = router.maxInFlightChunks.toLong() * FILE_LIMITS.chunkSizeBytes
        if (orchestrator.maxStagedBytes < window) {
            add(
                "Max staged bytes (${orchestrator.maxStagedBytes}) must hold the push window " +
                        "(${router.maxInFlightChunks} chunks of ${FILE_LIMITS.chunkSizeBytes} bytes = $window)",
            )
        }

        // The fetch holder pauses after a window without PROGRESS, and the receiver reports
        // PROGRESS at checkpoints: a window no larger than a checkpoint would leave the holder
        // waiting for the timed checkpoint on every window.
        if (router.largeFileStreamWindowBytes <= orchestrator.fileCheckpointBytes) {
            add(
                "Large-file stream window (${router.largeFileStreamWindowBytes} bytes) must be larger than the checkpoint " +
                        "size (${orchestrator.fileCheckpointBytes} bytes)",
            )
        }

        // The sender deposits at relays after chunkAckTimeout without ACKs; the receiver's gap
        // trigger must give it that chance before re-requesting.
        if (orchestrator.fileStallTimeout <= router.chunkAckTimeout) {
            add(
                "File stall timeout (${orchestrator.fileStallTimeout}) must be longer than the chunk ACK " +
                        "timeout (${router.chunkAckTimeout})",
            )
        }

        // A WebRTC link open waits sessionAwaitTimeout for its session; an offer left unanswered must
        // fail the session before that, so the next open builds a fresh one (docs/webrtc-health.md §1).
        if (config.webRtc.answerTimeout >= router.sessionAwaitTimeout) {
            add(
                "WebRTC answer timeout (${config.webRtc.answerTimeout}) must be shorter than the session await " +
                        "timeout (${router.sessionAwaitTimeout})",
            )
        }

        // The availability sweep judges each window by whether a ping drew a reply; a window no longer than the ping
        // interval can close before its ping is even sent, decaying every peer.
        if (router.sweepInterval <= router.pingInterval) {
            add(
                "Availability sweep (${router.sweepInterval}) must be longer than the ping interval " +
                        "(${router.pingInterval})",
            )
        }

        // The newcomer's session covers the whole human and network round trip, while the
        // bootstrap envelope TTL only bounds replay; a session shorter than the envelope would
        // burn the secret while the intro can still arrive.
        if (orchestrator.onboardingSessionLifetime <= router.bootstrapIntroLifetime) {
            add(
                "Onboarding session lifetime (${orchestrator.onboardingSessionLifetime}) must be longer than " +
                        "the bootstrap intro lifetime (${router.bootstrapIntroLifetime})",
            )
        }

        // A call rings for callRingWindow after it starts: waking a phone for it later is no use
        // (docs/mobile/push-notifications.md §1.3).
        if (router.pushWakeCallWindow > orchestrator.callRingWindow) {
            add(
                "Call push wake window (${router.pushWakeCallWindow}) must not be longer than the call ring window " +
                        "(${orchestrator.callRingWindow})",
            )
        }

        // A device that quits must not take back a decline while the call may still ring elsewhere (§5.2 there).
        if (router.ownDeviceDeclinesKept < orchestrator.callRingWindow) {
            add(
                "Declines of a device that left (kept for ${router.ownDeviceDeclinesKept}) must hold for the call ring " +
                        "window (${orchestrator.callRingWindow})",
            )
        }
    }
}
