import UIKit

/// Takes what another app shares and opens YapYap, which asks for the room. iOS runs it as a process of its own, without
/// the app's data, so it only leaves the share where the app picks it up.
final class ShareViewController: UIViewController {
    private let spinner = UIActivityIndicatorView(style: .large)

    override func viewDidLoad() {
        super.viewDidLoad()
        spinner.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(spinner)
        NSLayoutConstraint.activate([
            spinner.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            spinner.centerYAnchor.constraint(equalTo: view.centerYAnchor),
        ])
        spinner.startAnimating()
        let items = (extensionContext?.inputItems ?? []).compactMap { $0 as? NSExtensionItem }
        let attachments = items.flatMap { $0.attachments ?? [] }
        Task { await take(attachments) }
    }

    private func take(_ attachments: [NSItemProvider]) async {
        var missed = attachments.isEmpty
        do {
            let share = try OutgoingShare()
            for attachment in attachments {
                do { try await share.add(attachment) } catch { missed = true }
            }
            guard try share.finish() else {
                close(saying: "YapYap can't read what was shared.")
                return
            }
        } catch {
            close(saying: "YapYap can't take what was shared: \(error.localizedDescription)")
            return
        }
        if missed { await say("Some of what was shared can't be read and was left out.") }
        if await openApp() {
            extensionContext?.completeRequest(returningItems: nil)
        } else {
            close(saying: "Open YapYap to choose the room.")
        }
    }

    /// iOS has no call for a share extension to open its app; the application at the end of the responder chain does it.
    /// The compiler refuses the method in an extension, so it is called by its name.
    private func openApp() async -> Bool {
        typealias Open = @convention(c) (
            UIApplication, Selector, NSURL, NSDictionary, @escaping @convention(block) (Bool) -> Void
        ) -> Void
        let open = NSSelectorFromString("openURL:options:completionHandler:")
        guard let url = NSURL(string: "yapyap://share"),
            let application = sequence(first: self as UIResponder, next: \.next).lazy
                .compactMap({ $0 as? UIApplication }).first,
            application.responds(to: open)
        else { return false }
        let call = unsafeBitCast(application.method(for: open), to: Open.self)
        return await withCheckedContinuation { opened in
            call(application, open, url, [:]) { opened.resume(returning: $0) }
        }
    }

    private func close(saying message: String) {
        Task {
            await say(message)
            extensionContext?.completeRequest(returningItems: nil)
        }
    }

    private func say(_ message: String) async {
        spinner.stopAnimating()
        await withCheckedContinuation { (done: CheckedContinuation<Void, Never>) in
            let alert = UIAlertController(title: "YapYap", message: message, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in done.resume() })
            present(alert, animated: true)
        }
    }
}
