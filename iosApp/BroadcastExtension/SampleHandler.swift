import CoreMedia
import ImageIO
import ReplayKit

/// Hands the phone's screen to the call in the app: a process of its own, which iOS starts from its broadcast picker and
/// ends when the user stops the broadcast. The app's side, and the wire between them, is `ScreenBroadcast` in :core.
final class SampleHandler: RPBroadcastSampleHandler {
    private var connection: AppConnection?

    override func broadcastStarted(withSetupInfo setupInfo: [String: NSObject]?) {
        guard let connection = AppConnection.open(onClosed: { [weak self] in self?.end("Screen sharing in YapYap ended.") })
        else {
            end("To share your screen, start sharing it from a call in YapYap.")
            return
        }
        self.connection = connection
    }

    override func broadcastFinished() {
        connection?.close()
    }

    override func processSampleBuffer(_ sampleBuffer: CMSampleBuffer, with sampleBufferType: RPSampleBufferType) {
        guard sampleBufferType == .video, let picture = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        connection?.send(picture, rotation: rotation(of: sampleBuffer), at: sampleBuffer.presentationTimeStamp.seconds)
    }

    /// iOS shows the reason to the user; a broadcast ends in no other way from here.
    private func end(_ reason: String) {
        finishBroadcastWithError(
            NSError(domain: "org.yapyap.broadcast", code: 1, userInfo: [NSLocalizedDescriptionKey: reason]))
    }

    /// How far to turn the picture clockwise to stand upright, in degrees.
    private func rotation(of sampleBuffer: CMSampleBuffer) -> Int32 {
        let attachment = CMGetAttachment(
            sampleBuffer, key: RPVideoSampleOrientationKey as CFString, attachmentModeOut: nil) as? NSNumber
        switch attachment.flatMap({ CGImagePropertyOrientation(rawValue: $0.uint32Value) }) {
        case .left, .leftMirrored: return 90
        case .down, .downMirrored: return 180
        case .right, .rightMirrored: return 270
        default: return 0
        }
    }
}
