// The AlarmKit calls of kmptoolkit-scheduler-ringing, exposed to Kotlin through Objective-C. Only Foundation types
// cross the boundary and nothing is decided here: the Kotlin side holds the logic.

import ActivityKit
import AlarmKit
import AppIntents
import Foundation
import SwiftUI
import UIKit

/// The metadata of every alarm of the library. An app's widget extension declares a type of the same name and fields.
@available(iOS 26.0, *)
struct KMPTAlarmMetadata: AlarmMetadata {
    let values: [String: String]
}

/// Everything one alarm is scheduled with. A null text or a non-positive duration leaves that part out.
@objc(KMPTAlarmKitSpec)
public final class KMPTAlarmKitSpec: NSObject {
    /// 0 no schedule (a timer), 1 a fixed date, 2 a time of day.
    @objc public var scheduleKind: Int = 0
    @objc public var fireAtEpochSeconds: Double = 0
    @objc public var hour: Int = 0
    @objc public var minute: Int = 0
    /// 1 Monday to 7 Sunday; empty for no repetition.
    @objc public var weekdays: [NSNumber] = []
    @objc public var title: String = ""
    @objc public var titleKey: String?
    @objc public var titleTable: String?
    @objc public var stopLabel: String = ""
    /// The second button: its behaviour is the countdown when `customIntent` is null, else the intent.
    @objc public var secondaryLabel: String?
    @objc public var secondarySymbol: String = "zzz"
    @objc public var customIntent: Any?
    @objc public var preAlertSeconds: Double = 0
    @objc public var postAlertSeconds: Double = 0
    @objc public var countdownTitle: String?
    @objc public var pauseLabel: String?
    @objc public var pausedTitle: String?
    @objc public var resumeLabel: String?
    @objc public var hasTint: Bool = false
    /// 0xAARRGGBB.
    @objc public var tintArgb: Int64 = 0
    @objc public var soundFileName: String?
    @objc public var metadata: [String: String] = [:]
    @objc public var darkButtonText: Bool = false
    @objc public var stopIntent: Any?
}

/// One alarm the system holds for the app.
@objc(KMPTAlarmKitEntry)
public final class KMPTAlarmKitEntry: NSObject {
    @objc public let uuid: String
    /// 0 scheduled, 1 countdown, 2 paused, 3 alerting.
    @objc public let state: Int
    @objc public let hasPreAlert: Bool
    @objc public let hasPostAlert: Bool
    @objc public let repeats: Bool
    /// The date of a fixed schedule in epoch seconds, else 0.
    @objc public let fixedEpochSeconds: Double
    @objc public let preAlertSeconds: Double

    init(
        uuid: String, state: Int, hasPreAlert: Bool, hasPostAlert: Bool, repeats: Bool,
        fixedEpochSeconds: Double, preAlertSeconds: Double
    ) {
        self.uuid = uuid
        self.state = state
        self.hasPreAlert = hasPreAlert
        self.hasPostAlert = hasPostAlert
        self.repeats = repeats
        self.fixedEpochSeconds = fixedEpochSeconds
        self.preAlertSeconds = preAlertSeconds
    }
}

/// A running observation; `cancel` ends it.
@objc(KMPTAlarmKitObservation)
public final class KMPTAlarmKitObservation: NSObject {
    private let task: Task<Void, Never>?

    init(task: Task<Void, Never>?) {
        self.task = task
    }

    @objc public func cancel() {
        task?.cancel()
    }
}

@objc(KMPTAlarmKitBridge)
public final class KMPTAlarmKitBridge: NSObject {

    @objc public static func isSupported() -> Bool {
        if #available(iOS 26.0, *) { return true }
        return false
    }

    @objc public static func isLiveActivityIntent(_ intent: Any) -> Bool {
        if #available(iOS 17.0, *) { return intent is any LiveActivityIntent }
        return false
    }

    /// 0 unsupported, 1 not determined, 2 denied, 3 authorized.
    @objc public static func authorizationState() -> Int {
        guard #available(iOS 26.0, *) else { return 0 }
        return code(AlarmManager.shared.authorizationState)
    }

    @objc public static func requestAuthorization(_ completion: @escaping () -> Void) {
        guard #available(iOS 26.0, *) else { completion(); return }
        Task {
            // A failure leaves the state as it was; the caller reads it again.
            _ = try? await AlarmManager.shared.requestAuthorization()
            completion()
        }
    }

    /// Completes with 0 on success, 1 when the system accepts no more alarms, 2 and a message otherwise.
    @objc public static func schedule(
        _ uuid: String,
        spec: KMPTAlarmKitSpec,
        completion: @escaping (Int, String?) -> Void
    ) {
        guard #available(iOS 26.0, *), let id = UUID(uuidString: uuid) else {
            completion(2, "AlarmKit is not available")
            return
        }
        let parts = Parts(spec)
        let attributes = AlarmAttributes<KMPTAlarmMetadata>(
            presentation: parts.presentation,
            metadata: KMPTAlarmMetadata(values: spec.metadata),
            tintColor: parts.tint
        )
        let configuration = AlarmManager.AlarmConfiguration<KMPTAlarmMetadata>(
            countdownDuration: parts.countdownDuration,
            schedule: parts.schedule,
            attributes: attributes,
            stopIntent: spec.stopIntent as? any LiveActivityIntent,
            secondaryIntent: spec.customIntent as? any LiveActivityIntent,
            sound: parts.sound
        )
        Task {
            do {
                _ = try await AlarmManager.shared.schedule(id: id, configuration: configuration)
                completion(0, nil)
            } catch let error as AlarmManager.AlarmError where error == .maximumLimitReached {
                completion(1, nil)
            } catch {
                completion(2, String(reflecting: error))
            }
        }
    }

    /// What `schedule` would hand to AlarmKit, intents aside, as JSON. For the library's tests.
    @objc public static func describe(_ spec: KMPTAlarmKitSpec) -> String? {
        guard #available(iOS 26.0, *) else { return nil }
        let parts = Parts(spec)
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        encoder.dateEncodingStrategy = .secondsSince1970
        func json<T: Encodable>(_ value: T?) -> String {
            guard let value, let data = try? encoder.encode(value) else { return "null" }
            return String(decoding: data, as: UTF8.self)
        }
        var red: CGFloat = 0, green: CGFloat = 0, blue: CGFloat = 0, alpha: CGFloat = 0
        UIColor(parts.tint).getRed(&red, green: &green, blue: &blue, alpha: &alpha)
        let tint = [red, green, blue, alpha].map { Int(($0 * 255).rounded()) }
        return "{\"countdownDuration\":\(json(parts.countdownDuration)),"
            + "\"metadata\":\(json(KMPTAlarmMetadata(values: spec.metadata))),"
            + "\"presentation\":\(json(parts.presentation)),\"schedule\":\(json(parts.schedule)),"
            + "\"sound\":\(json(String(describing: parts.sound))),\"tint\":\(json(tint))}"
    }

    @objc public static func stop(_ uuid: String) -> String? {
        guard #available(iOS 26.0, *) else { return nil }
        return perform(uuid) { try AlarmManager.shared.stop(id: $0) }
    }

    @objc public static func countdown(_ uuid: String) -> String? {
        guard #available(iOS 26.0, *) else { return "AlarmKit is not available" }
        return perform(uuid) { try AlarmManager.shared.countdown(id: $0) }
    }

    @objc public static func cancel(_ uuid: String) -> String? {
        guard #available(iOS 26.0, *) else { return nil }
        return perform(uuid) { try AlarmManager.shared.cancel(id: $0) }
    }

    @objc public static func pause(_ uuid: String) -> String? {
        guard #available(iOS 26.0, *) else { return nil }
        return perform(uuid) { try AlarmManager.shared.pause(id: $0) }
    }

    @objc public static func resume(_ uuid: String) -> String? {
        guard #available(iOS 26.0, *) else { return nil }
        return perform(uuid) { try AlarmManager.shared.resume(id: $0) }
    }

    /// The app's alarms, or null when the system would not list them.
    @objc public static func alarms() -> [KMPTAlarmKitEntry]? {
        guard #available(iOS 26.0, *) else { return [] }
        return (try? AlarmManager.shared.alarms)?.map { entry($0) }
    }

    /// Calls `onChange` on an arbitrary thread with the alarms now (null when they cannot be listed), then with
    /// those of every update.
    @objc public static func observeAlarms(
        _ onChange: @escaping ([KMPTAlarmKitEntry]?) -> Void
    ) -> KMPTAlarmKitObservation {
        guard #available(iOS 26.0, *) else {
            onChange([])
            return KMPTAlarmKitObservation(task: nil)
        }
        return KMPTAlarmKitObservation(task: Task {
            // Subscribed before the first read, so that a change in between is not lost.
            var updates = AlarmManager.shared.alarmUpdates.makeAsyncIterator()
            onChange(alarms())
            while let changed = try? await updates.next() { onChange(changed.map { entry($0) }) }
        })
    }

    /// Calls `onChange` on an arbitrary thread with the authorization state now, then with every change.
    @objc public static func observeAuthorization(_ onChange: @escaping (Int) -> Void) -> KMPTAlarmKitObservation {
        guard #available(iOS 26.0, *) else {
            onChange(0)
            return KMPTAlarmKitObservation(task: nil)
        }
        return KMPTAlarmKitObservation(task: Task {
            var updates = AlarmManager.shared.authorizationUpdates.makeAsyncIterator()
            onChange(authorizationState())
            while let changed = try? await updates.next() { onChange(code(changed)) }
        })
    }

    @available(iOS 26.0, *)
    private static func code(_ state: AlarmManager.AuthorizationState) -> Int {
        switch state {
        case .notDetermined: return 1
        case .denied: return 2
        case .authorized: return 3
        @unknown default: return 2
        }
    }

    @available(iOS 26.0, *)
    private static func entry(_ alarm: Alarm) -> KMPTAlarmKitEntry {
        let state: Int
        switch alarm.state {
        case .scheduled: state = 0
        case .countdown: state = 1
        case .paused: state = 2
        case .alerting: state = 3
        @unknown default: state = 0
        }
        var repeats = false
        var fixedEpochSeconds: Double = 0
        switch alarm.schedule {
        case .fixed(let date)?: fixedEpochSeconds = date.timeIntervalSince1970
        case .relative(let relative)?:
            if case .weekly(let days) = relative.repeats { repeats = !days.isEmpty }
        default: break
        }
        return KMPTAlarmKitEntry(
            uuid: alarm.id.uuidString,
            state: state,
            hasPreAlert: alarm.countdownDuration?.preAlert != nil,
            hasPostAlert: alarm.countdownDuration?.postAlert != nil,
            repeats: repeats,
            fixedEpochSeconds: fixedEpochSeconds,
            preAlertSeconds: alarm.countdownDuration?.preAlert ?? 0
        )
    }

    @available(iOS 26.0, *)
    private static func perform(_ uuid: String, _ action: (UUID) throws -> Void) -> String? {
        guard let id = UUID(uuidString: uuid) else { return "not a UUID" }
        do {
            try action(id)
            return nil
        } catch {
            return String(reflecting: error)
        }
    }
}

/// The AlarmKit values of a spec.
@available(iOS 26.0, *)
private struct Parts {
    let presentation: AlarmPresentation
    let schedule: Alarm.Schedule?
    let countdownDuration: Alarm.CountdownDuration?
    let tint: Color
    let sound: AlertConfiguration.AlertSound

    init(_ spec: KMPTAlarmKitSpec) {
        func text(_ value: String) -> LocalizedStringResource { "\(value)" }
        func button(_ label: String, _ symbol: String) -> AlarmButton {
            AlarmButton(text: text(label), textColor: spec.darkButtonText ? .black : .white, systemImageName: symbol)
        }

        var title = text(spec.title)
        if let key = spec.titleKey {
            title = LocalizedStringResource(String.LocalizationValue(key), table: spec.titleTable)
        }

        var secondary: AlarmButton?
        var behavior: AlarmPresentation.Alert.SecondaryButtonBehavior?
        if let label = spec.secondaryLabel {
            secondary = button(label, spec.secondarySymbol)
            behavior = spec.customIntent == nil ? .countdown : .custom
        }
        let alert: AlarmPresentation.Alert
        if #available(iOS 26.1, *) {
            alert = AlarmPresentation.Alert(title: title, secondaryButton: secondary, secondaryButtonBehavior: behavior)
        } else {
            alert = AlarmPresentation.Alert(
                title: title,
                stopButton: button(spec.stopLabel, "stop.fill"),
                secondaryButton: secondary,
                secondaryButtonBehavior: behavior
            )
        }

        var countdown: AlarmPresentation.Countdown?
        if let countdownTitle = spec.countdownTitle {
            countdown = AlarmPresentation.Countdown(
                title: text(countdownTitle),
                pauseButton: spec.pauseLabel.map { button($0, "pause.fill") }
            )
        }
        var paused: AlarmPresentation.Paused?
        if let pausedTitle = spec.pausedTitle, let resumeLabel = spec.resumeLabel {
            paused = AlarmPresentation.Paused(title: text(pausedTitle), resumeButton: button(resumeLabel, "play.fill"))
        }
        presentation = AlarmPresentation(alert: alert, countdown: countdown, paused: paused)

        switch spec.scheduleKind {
        case 1:
            schedule = .fixed(Date(timeIntervalSince1970: spec.fireAtEpochSeconds))
        case 2:
            let week: [Locale.Weekday] = [.monday, .tuesday, .wednesday, .thursday, .friday, .saturday, .sunday]
            let days = spec.weekdays.map { week[$0.intValue - 1] }
            schedule = .relative(Alarm.Schedule.Relative(
                time: Alarm.Schedule.Relative.Time(hour: spec.hour, minute: spec.minute),
                repeats: days.isEmpty ? .never : .weekly(days)
            ))
        default:
            schedule = nil
        }

        let preAlert: TimeInterval? = spec.preAlertSeconds > 0 ? spec.preAlertSeconds : nil
        let postAlert: TimeInterval? = spec.postAlertSeconds > 0 ? spec.postAlertSeconds : nil
        countdownDuration = preAlert == nil && postAlert == nil
            ? nil
            : Alarm.CountdownDuration(preAlert: preAlert, postAlert: postAlert)

        if spec.hasTint {
            let argb = UInt32(truncatingIfNeeded: spec.tintArgb)
            func channel(_ shift: UInt32) -> Double { Double((argb >> shift) & 0xFF) / 255 }
            tint = Color(.sRGB, red: channel(16), green: channel(8), blue: channel(0), opacity: channel(24))
        } else {
            tint = .accentColor
        }

        if let file = spec.soundFileName {
            sound = .named(file)
        } else {
            sound = .default
        }
    }
}
