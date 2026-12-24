package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.*

/**
 * Adds [track] to [connection] on a transceiver of its own (docs/modules/av/design.md §7.3, §13.1), returning the sender.
 * Its role survives in the SDP as the section's `a=msid` track id: a fresh transceiver's sender takes the track's
 * id. `addTrack` cannot be used for this: libwebrtc reuses a transceiver it created while answering the remote
 * peer's offer, and that transceiver's sender keeps the random id it got then, so the peer's `senderTrackId` reads a
 * random id and cannot tell the camera from the screen. Null where the platform cannot add one this way (no media
 * yet, as with [receiverMid]); the caller falls back to `addTrack`.
 */
internal expect fun addTrackOnOwnTransceiver(
    connection: WebRtcPeerConnection,
    track: WebRtcMedia.Track,
): WebRtc.RtpSender?
