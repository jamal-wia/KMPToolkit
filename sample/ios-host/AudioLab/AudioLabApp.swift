import SampleShared
import SwiftUI

@main
struct AudioLabApp: App {
    init() {
        registerAlarmIntents()
    }

    var body: some Scene {
        WindowGroup { LabView().ignoresSafeArea() }
    }
}

/// The Compose screen of :sample:shared; it handles the safe area itself.
struct LabView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        IosLabPlatformKt.MainViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}
