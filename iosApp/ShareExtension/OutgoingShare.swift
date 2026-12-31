import UIKit
import UniformTypeIdentifiers

/// One share on its way to the app, whose `IosShares` describes the folder. It is put together beside the others and
/// moved to them when it is complete, so the app never sees half of one. Items are added one after another, never two at once.
final class OutgoingShare: @unchecked Sendable {
    /// The formats a message shows, before others that an app offers of the same picture.
    private static let preferred: [UTType] = [.gif, .png, .jpeg, .webP, .movie]

    private let shares: URL
    private let folder: URL
    private var files = 0
    private var texts: [String] = []

    init() throws {
        let manager = FileManager.default
        guard let group = Bundle.main.object(forInfoDictionaryKey: "YapYapAppGroup") as? String,
            let container = manager.containerURL(forSecurityApplicationGroupIdentifier: group)
        else { throw CocoaError(.fileNoSuchFile) }
        // Caches are in no backup.
        let caches = container.appendingPathComponent("Library/Caches", isDirectory: true)
        let unfinished = caches.appendingPathComponent("unfinished-shares", isDirectory: true)
        // Left by a share that iOS ended.
        try? manager.removeItem(at: unfinished)
        shares = caches.appendingPathComponent("shares", isDirectory: true)
        folder = unfinished.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try manager.createDirectory(at: shares, withIntermediateDirectories: true)
        try manager.createDirectory(at: folder, withIntermediateDirectories: true)
    }

    func add(_ item: NSItemProvider) async throws {
        let isFile = item.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier)
        if !isFile && item.hasItemConformingToTypeIdentifier(UTType.url.identifier) {
            try await addText(item, as: .url)
        } else if !isFile && item.hasItemConformingToTypeIdentifier(UTType.plainText.identifier) {
            try await addText(item, as: .plainText)
        } else {
            try await addFile(item)
        }
    }

    /// Hands the share to the app; false when nothing is in it.
    func finish() throws -> Bool {
        if files == 0 && texts.isEmpty { return false }
        if !texts.isEmpty {
            try Data(texts.joined(separator: "\n").utf8).write(to: folder.appendingPathComponent("text"))
        }
        try FileManager.default.moveItem(at: folder, to: shares.appendingPathComponent(folder.lastPathComponent))
        return true
    }

    private func addText(_ item: NSItemProvider, as type: UTType) async throws {
        switch try await item.loadItem(forTypeIdentifier: type.identifier) {
        case let url as URL where url.isFileURL: try place(url)
        case let url as URL: texts.append(url.absoluteString)
        case let text as String: texts.append(text)
        case let data as Data: texts.append(String(decoding: data, as: UTF8.self))
        default: throw CocoaError(.fileReadUnknown)
        }
    }

    private func addFile(_ item: NSItemProvider) async throws {
        let offered = item.registeredTypeIdentifiers.filter { $0 != UTType.fileURL.identifier }
        let shown = Self.preferred.lazy.compactMap { type in
            offered.first { UTType($0)?.conforms(to: type) == true }
        }.first
        do {
            guard let type = shown ?? offered.first else { throw CocoaError(.fileReadUnknown) }
            try await copyFile(of: item, type: type)
        } catch {
            // A file that comes only as its address, or a picture that comes only as itself (an edited screenshot).
            let identifier = item.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier)
                ? UTType.fileURL.identifier : UTType.image.identifier
            switch try await item.loadItem(forTypeIdentifier: identifier) {
            case let url as URL where url.isFileURL: try place(url)
            case let image as UIImage:
                guard let png = image.pngData() else { throw error }
                try png.write(to: newPlace(named: "image.png"))
            default: throw error
            }
        }
    }

    /// iOS deletes the file it hands over as soon as the callback returns, so it is copied there.
    private func copyFile(of item: NSItemProvider, type: String) async throws {
        try await withCheckedThrowingContinuation { (done: CheckedContinuation<Void, Error>) in
            _ = item.loadFileRepresentation(forTypeIdentifier: type) { url, error in
                done.resume(with: Result {
                    guard let url else { throw error ?? CocoaError(.fileReadUnknown) }
                    try self.place(url)
                })
            }
        }
    }

    private func place(_ file: URL) throws {
        let reachable = file.startAccessingSecurityScopedResource()
        defer { if reachable { file.stopAccessingSecurityScopedResource() } }
        // A folder is no file to send.
        guard try file.resourceValues(forKeys: [.isDirectoryKey]).isDirectory != true else {
            throw CocoaError(.fileReadUnsupportedScheme)
        }
        try FileManager.default.copyItem(at: file, to: newPlace(named: file.lastPathComponent))
    }

    /// Each file has a folder of its own, as two may have the same name.
    private func newPlace(named name: String) throws -> URL {
        let own = folder.appendingPathComponent("files/\(files)", isDirectory: true)
        try FileManager.default.createDirectory(at: own, withIntermediateDirectories: true)
        files += 1
        return own.appendingPathComponent(name)
    }
}
