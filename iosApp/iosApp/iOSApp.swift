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
        }
    }
}
