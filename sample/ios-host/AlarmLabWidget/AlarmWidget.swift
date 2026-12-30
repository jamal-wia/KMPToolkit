// The widget extension template of docs/kmptoolkit-scheduler-ringing/03-guide.md, as it stands there.
import ActivityKit
import AlarmKit
import SwiftUI
import WidgetKit

@available(iOS 26.0, *)
struct KMPTAlarmMetadata: AlarmMetadata {
    let values: [String: String]
}

@available(iOS 26.0, *)
struct AlarmLiveActivity: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: AlarmAttributes<KMPTAlarmMetadata>.self) { context in
            AlarmCountdownView(attributes: context.attributes, state: context.state)
                .padding()
        } dynamicIsland: { context in
            DynamicIsland {
                DynamicIslandExpandedRegion(.center) {
                    AlarmCountdownView(attributes: context.attributes, state: context.state)
                }
            } compactLeading: {
                Image(systemName: "alarm")
            } compactTrailing: {
                AlarmRemainingView(state: context.state)
            } minimal: {
                Image(systemName: "alarm")
            }
            .keylineTint(context.attributes.tintColor)
        }
    }
}

@available(iOS 26.0, *)
struct AlarmCountdownView: View {
    let attributes: AlarmAttributes<KMPTAlarmMetadata>
    let state: AlarmPresentationState

    var body: some View {
        VStack {
            if case .paused = state.mode, let paused = attributes.presentation.paused {
                Text(paused.title)
            } else if let countdown = attributes.presentation.countdown {
                Text(countdown.title)
            }
            AlarmRemainingView(state: state)
        }
        .foregroundStyle(attributes.tintColor)
    }
}

@available(iOS 26.0, *)
struct AlarmRemainingView: View {
    let state: AlarmPresentationState

    var body: some View {
        if case .countdown(let countdown) = state.mode {
            Text(timerInterval: Date.now...max(Date.now, countdown.fireDate))
                .monospacedDigit()
        }
    }
}

@main
struct AlarmWidgets: WidgetBundle {
    var body: some Widget {
        if #available(iOS 26.0, *) {
            AlarmLiveActivity()
        }
    }
}
