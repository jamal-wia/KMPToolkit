import AppIntents
import SampleShared

/// The App Intents of the alarm buttons. They belong to the app target: the system does not find intents compiled
/// into a library.
@available(iOS 17.0, *)
struct AlarmStoppedIntent: LiveActivityIntent {
    static let title: LocalizedStringResource = "Alarm stopped"
    @Parameter(title: "Id") var id: String
    init() {}
    init(id: String) { self.id = id }
    func perform() async throws -> some IntentResult {
        AlarmLabIosKt.recordAlarmLabEvent(text: "stop intent performed for \(id)")
        return .result()
    }
}

@available(iOS 17.0, *)
struct AlarmButtonIntent: LiveActivityIntent {
    static let title: LocalizedStringResource = "Alarm button"
    @Parameter(title: "Id") var id: String
    init() {}
    init(id: String) { self.id = id }
    func perform() async throws -> some IntentResult {
        AlarmLabIosKt.recordAlarmLabEvent(text: "custom button intent performed for \(id)")
        return .result()
    }
}

/// Hands the intents to the shared code, which arms the alarms. AlarmKit is from iOS 26.
func registerAlarmIntents() {
    guard #available(iOS 26.0, *) else { return }
    AlarmLabIosKt.registerAlarmLabIntents(
        stopOptions: { id in
            AlarmKitOptions(
                localizedTitle: nil,
                countdown: nil,
                customButton: nil,
                stopIntent: AlarmStoppedIntent(id: id)
            )
        },
        customIntent: { id in AlarmButtonIntent(id: id) }
    )
}
