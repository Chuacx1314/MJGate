import ActivityKit
import AppIntents
import SwiftUI
import WidgetKit

@main
struct MJGateLiveActivityBundle: WidgetBundle {
    var body: some Widget {
        GateLiveActivityWidget()
        GateQuickCh1Widget()
        GateQuickCh2Widget()
        GateQuickDualWidget()
        if #available(iOS 18.0, *) {
            GateCh1ControlWidget()
            GateCh2ControlWidget()
        }
    }
}

struct GateLiveActivityWidget: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: GateActivityAttributes.self) { context in
            LockScreenBannerView(context: context)
                .activityBackgroundTint(Color(activityHex: 0x161719).opacity(0.92))
                .activitySystemActionForegroundColor(.white)
        } dynamicIsland: { context in
            let accent = Color(activityHex: context.state.accentHex)
            return DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    HStack(spacing: 6) {
                        Image(systemName: symbolName(for: context.state))
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(accent)
                        VStack(alignment: .leading, spacing: 1) {
                            Text(context.attributes.channelLabel)
                                .font(.caption.weight(.bold))
                                .foregroundStyle(.white)
                                .lineLimit(1)
                            Text(context.attributes.isDemo ? "\(context.attributes.deviceName) · 演示" : context.attributes.deviceName)
                                .font(.caption2)
                                .foregroundStyle(.white.opacity(0.65))
                                .lineLimit(1)
                        }
                    }
                    .padding(.leading, 4)
                }

                DynamicIslandExpandedRegion(.trailing) {
                    timerBadge(state: context.state, accent: accent, compact: false)
                        .padding(.trailing, 4)
                }

                DynamicIslandExpandedRegion(.bottom) {
                    VStack(spacing: 8) {
                        if let endDate = context.state.endDate,
                           endDate > context.state.startDate,
                           context.state.kind == .countdown || context.state.kind == .cooldown {
                            ProgressView(timerInterval: context.state.startDate...endDate, countsDown: true) {
                                EmptyView()
                            } currentValueLabel: {
                                EmptyView()
                            }
                            .progressViewStyle(.linear)
                            .tint(accent)
                        }

                        HStack(spacing: 10) {
                            Text(context.state.statusText)
                                .font(.caption.weight(.medium))
                                .foregroundStyle(.white.opacity(0.9))
                                .lineLimit(1)
                            Spacer()
                            if context.state.showQuickAction {
                                Button(intent: GateLiveActivityActionIntent(
                                    deviceId: context.attributes.deviceId,
                                    channel: context.attributes.channel,
                                    actionKind: (context.state.kind == .latchOpen || context.state.kind == .countdown) ? "close" : "trigger",
                                    isDemo: context.attributes.isDemo
                                )) {
                                    Text(context.state.quickActionTitle)
                                        .font(.caption2.weight(.semibold))
                                        .foregroundStyle(Color(activityHex: 0x131314))
                                        .padding(.horizontal, 12)
                                        .padding(.vertical, 5)
                                        .background(accent, in: Capsule())
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                    .padding(.horizontal, 4)
                    .padding(.top, 2)
                }
            } compactLeading: {
                Image(systemName: symbolName(for: context.state))
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(accent)
            } compactTrailing: {
                timerBadge(state: context.state, accent: accent, compact: true)
            } minimal: {
                Image(systemName: symbolName(for: context.state))
                    .font(.caption2.weight(.bold))
                    .foregroundStyle(accent)
            }
        }
    }
}

private struct LockScreenBannerView: View {
    let context: ActivityViewContext<GateActivityAttributes>

    var body: some View {
        let accent = Color(activityHex: context.state.accentHex)
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 10) {
                ZStack {
                    Circle()
                        .fill(accent.opacity(0.20))
                        .frame(width: 36, height: 36)
                    Image(systemName: symbolName(for: context.state))
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(accent)
                }

                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 6) {
                        Text(context.attributes.channelLabel)
                            .font(.subheadline.weight(.bold))
                            .foregroundStyle(.white)
                        if context.attributes.isDemo {
                            Text("演示")
                                .font(.system(size: 9, weight: .bold))
                                .foregroundStyle(Color(activityHex: 0x131314))
                                .padding(.horizontal, 5)
                                .padding(.vertical, 2)
                                .background(Color.white.opacity(0.85), in: Capsule())
                        }
                    }
                    Text("\(context.attributes.deviceName) · \(context.state.statusText)")
                        .font(.caption)
                        .foregroundStyle(.white.opacity(0.75))
                        .lineLimit(1)
                }

                Spacer()

                timerBadge(state: context.state, accent: accent, compact: false)
            }

            if let endDate = context.state.endDate,
               endDate > context.state.startDate,
               context.state.kind == .countdown || context.state.kind == .cooldown {
                ProgressView(timerInterval: context.state.startDate...endDate, countsDown: true) {
                    EmptyView()
                } currentValueLabel: {
                    EmptyView()
                }
                .progressViewStyle(.linear)
                .tint(accent)
            }

            if context.state.showQuickAction {
                HStack {
                    Spacer()
                    Button(intent: GateLiveActivityActionIntent(
                        deviceId: context.attributes.deviceId,
                        channel: context.attributes.channel,
                        actionKind: (context.state.kind == .latchOpen || context.state.kind == .countdown) ? "close" : "trigger",
                        isDemo: context.attributes.isDemo
                    )) {
                        Text(context.state.quickActionTitle)
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(Color(activityHex: 0x131314))
                            .padding(.horizontal, 14)
                            .padding(.vertical, 6)
                            .background(accent, in: Capsule())
                    }
                    .buttonStyle(.plain)
                }
            }
        }
        .padding(14)
    }
}

@ViewBuilder
private func timerBadge(state: GateActivityAttributes.ContentState, accent: Color, compact: Bool) -> some View {
    switch state.kind {
    case .countdown, .cooldown:
        if let endDate = state.endDate, endDate > state.startDate {
            Text(timerInterval: state.startDate...endDate, countsDown: true)
                .font(compact ? .caption2.weight(.semibold) : .subheadline.weight(.bold))
                .monospacedDigit()
                .foregroundStyle(accent)
                .multilineTextAlignment(.trailing)
                .frame(maxWidth: compact ? 42 : 68, alignment: .trailing)
        } else {
            Text("0:00")
                .font(.caption2.weight(.semibold))
                .foregroundStyle(accent)
        }
    case .latchOpen:
        Text(timerInterval: state.startDate...state.startDate.addingTimeInterval(8 * 3600), countsDown: false)
            .font(compact ? .caption2.weight(.semibold) : .subheadline.weight(.bold))
            .monospacedDigit()
            .foregroundStyle(accent)
            .multilineTextAlignment(.trailing)
            .frame(maxWidth: compact ? 42 : 68, alignment: .trailing)
    case .triggerReceipt:
        Image(systemName: state.isError ? "xmark.circle.fill" : "checkmark.circle.fill")
            .font(compact ? .caption.weight(.bold) : .title3.weight(.semibold))
            .foregroundStyle(accent)
    }
}

private func symbolName(for state: GateActivityAttributes.ContentState) -> String {
    switch state.kind {
    case .countdown: return "timer"
    case .latchOpen: return "lock.open.fill"
    case .cooldown: return "hourglass"
    case .triggerReceipt: return state.isError ? "exclamationmark.triangle.fill" : "door.garage.open"
    }
}

private extension Color {
    init(activityHex: UInt32) {
        self.init(
            .sRGB,
            red: Double((activityHex >> 16) & 0xFF) / 255.0,
            green: Double((activityHex >> 8) & 0xFF) / 255.0,
            blue: Double(activityHex & 0xFF) / 255.0,
            opacity: 1.0
        )
    }
}
