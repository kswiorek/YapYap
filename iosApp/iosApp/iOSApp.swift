import SwiftUI
import ComposeApp

@main
struct iOSApp: App {
    init() {
        IosApp.shared.launch()
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
                // The share extension opens the app this way, also when it is on screen already.
                .onOpenURL { _ in IosApp.shared.receiveShares() }
        }
    }
}
