import Accelerate
import CoreVideo
import Foundation
import os

/// The connection to the app's `ScreenBroadcast`, which describes the wire. iOS gives this process 50 MB, so there is one
/// frame in memory: a picture that comes while the last is still being sent is dropped.
final class AppConnection {
    private struct Format {
        /// The longest and the shortest side at most, 0 for the screen's own.
        let long: Int32
        let short: Int32
        let frameRate: Int32
    }

    private struct State {
        var format: Format?
        var sending = false
        var closed = false
        var lastFrame = -Double.infinity
    }

    private static let headerBytes = 4 * MemoryLayout<Int32>.size

    private let socket: Int32
    private let onClosed: () -> Void
    private let state = OSAllocatedUnfairLock(initialState: State())
    private let writes = DispatchQueue(label: "org.yapyap.broadcast.writes")
    private var reads: DispatchSourceRead?

    // Touched only by whoever has set `sending`.
    private var frame = [UInt8]()

    /// Connects to the app; nil when no call there waits for a screen. onClosed runs once if the app ends the connection.
    static func open(onClosed: @escaping () -> Void) -> AppConnection? {
        guard let group = Bundle.main.object(forInfoDictionaryKey: "YapYapAppGroup") as? String,
            let directory = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group)
        else { return nil }
        let descriptor = Darwin.socket(AF_UNIX, SOCK_STREAM, 0)
        guard descriptor >= 0 else { return nil }
        guard connect(descriptor, to: directory.appendingPathComponent("screen").path) else {
            Darwin.close(descriptor)
            return nil
        }
        // A write after the app has gone fails instead of ending this process.
        var noSignal: Int32 = 1
        setsockopt(descriptor, SOL_SOCKET, SO_NOSIGPIPE, &noSignal, socklen_t(MemoryLayout<Int32>.size))
        return AppConnection(socket: descriptor, onClosed: onClosed)
    }

    private static func connect(_ descriptor: Int32, to path: String) -> Bool {
        var address = sockaddr_un()
        let bytes = Array(path.utf8)
        guard bytes.count < MemoryLayout.size(ofValue: address.sun_path) else { return false }
        address.sun_len = UInt8(MemoryLayout<sockaddr_un>.size)
        address.sun_family = sa_family_t(AF_UNIX)
        withUnsafeMutableBytes(of: &address.sun_path) { $0.copyBytes(from: bytes) }
        return withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.connect(descriptor, $0, socklen_t(MemoryLayout<sockaddr_un>.size)) == 0
            }
        }
    }

    private init(socket: Int32, onClosed: @escaping () -> Void) {
        self.socket = socket
        self.onClosed = onClosed
        // On the writes' queue, so that the socket is closed only while none runs.
        let reads = DispatchSource.makeReadSource(fileDescriptor: socket, queue: writes)
        reads.setEventHandler { [weak self] in self?.read() }
        reads.setCancelHandler { Darwin.close(socket) }
        self.reads = reads
        reads.resume()
    }

    /// Ends the connection, from this side.
    func close() {
        guard markClosed() else { return }
        // Also ends a write that waits for the app.
        shutdown(socket, SHUT_RDWR)
        reads?.cancel()
    }

    /// Sends the picture at the app's size and rate, unless the last one is still on its way.
    func send(_ picture: CVPixelBuffer, rotation: Int32, at seconds: Double) {
        let taken = state.withLock { state -> Format? in
            guard let format = state.format, !state.sending, !state.closed else { return nil }
            // With some room: the screen's own rate is no multiple of every rate asked for.
            guard seconds - state.lastFrame >= 0.9 / Double(max(1, format.frameRate)) else { return nil }
            state.sending = true
            state.lastFrame = seconds
            return format
        }
        guard let format = taken else { return }
        let ready = fill(from: picture, rotation: rotation, format: format)
        writes.async { [self] in
            let sent = !ready || write()
            state.withLock { $0.sending = false }
            if !sent { ended() }
        }
    }

    /// The app sends its format first, and nothing after it but the end.
    private func read() {
        if state.withLock({ $0.format != nil || $0.closed }) {
            ended()
            return
        }
        var request = [Int32](repeating: 0, count: 3)
        let wanted = 3 * MemoryLayout<Int32>.size
        guard recv(socket, &request, wanted, MSG_WAITALL) == wanted else {
            ended()
            return
        }
        let format = Format(long: request[0], short: request[1], frameRate: request[2])
        state.withLock { $0.format = format }
    }

    private func ended() {
        guard markClosed() else { return }
        reads?.cancel()
        onClosed()
    }

    /// True for the first to close.
    private func markClosed() -> Bool {
        state.withLock { state in
            defer { state.closed = true }
            return !state.closed
        }
    }

    private func write() -> Bool {
        frame.withUnsafeBytes { bytes in
            var done = 0
            while done < bytes.count {
                let written = Darwin.write(socket, bytes.baseAddress! + done, bytes.count - done)
                if written <= 0 { return false }
                done += written
            }
            return true
        }
    }

    /// Puts the picture into `frame`, scaled to the format with its shape kept; false for a picture that is not NV12.
    private func fill(from picture: CVPixelBuffer, rotation: Int32, format: Format) -> Bool {
        let pixelFormat = CVPixelBufferGetPixelFormatType(picture)
        guard pixelFormat == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
            || pixelFormat == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        else { return false }
        let from = (width: CVPixelBufferGetWidth(picture), height: CVPixelBufferGetHeight(picture))
        let long = Double(format.long == 0 ? Int32.max : format.long)
        let short = Double(format.short == 0 ? Int32.max : format.short)
        let scale = min(
            1, long / Double(max(from.width, from.height)), short / Double(min(from.width, from.height)))
        // Even, as the chroma plane has half the size.
        let width = max(2, Int(Double(from.width) * scale) / 2 * 2)
        let height = max(2, Int(Double(from.height) * scale) / 2 * 2)
        let luma = width * height
        let size = Self.headerBytes + luma + luma / 2
        if frame.count != size { frame = [UInt8](repeating: 0, count: size) }

        guard CVPixelBufferLockBaseAddress(picture, .readOnly) == kCVReturnSuccess else { return false }
        defer { CVPixelBufferUnlockBaseAddress(picture, .readOnly) }
        return frame.withUnsafeMutableBytes { bytes in
            let header = [Int32(width), Int32(height), rotation, Int32(bitPattern: pixelFormat)]
            header.withUnsafeBytes { bytes.copyMemory(from: $0) }
            let into = bytes.baseAddress! + Self.headerBytes
            var fromLuma = plane(0, of: picture)
            var fromChroma = plane(1, of: picture)
            var toLuma = vImage_Buffer(
                data: into, height: vImagePixelCount(height), width: vImagePixelCount(width), rowBytes: width)
            var toChroma = vImage_Buffer(
                data: into + luma, height: vImagePixelCount(height / 2), width: vImagePixelCount(width / 2),
                rowBytes: width)
            let flags = vImage_Flags(kvImageNoFlags)
            return vImageScale_Planar8(&fromLuma, &toLuma, nil, flags) == kvImageNoError
                && vImageScale_CbCr8(&fromChroma, &toChroma, nil, flags) == kvImageNoError
        }
    }

    private func plane(_ index: Int, of picture: CVPixelBuffer) -> vImage_Buffer {
        vImage_Buffer(
            data: CVPixelBufferGetBaseAddressOfPlane(picture, index),
            height: vImagePixelCount(CVPixelBufferGetHeightOfPlane(picture, index)),
            width: vImagePixelCount(CVPixelBufferGetWidthOfPlane(picture, index)),
            rowBytes: CVPixelBufferGetBytesPerRowOfPlane(picture, index))
    }
}
