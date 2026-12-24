import AppIntents
import SwiftUI
import WidgetKit

struct GateWidgetEntry: TimelineEntry {
    let date: Date
}

struct GateWidgetProvider: TimelineProvider {
    func placeholder(in context: Context) -> GateWidgetEntry {
        GateWidgetEntry(date: Date())
    }

    func getSnapshot(in context: Context, completion: @escaping (GateWidgetEntry) -> Void) {
        completion(GateWidgetEntry(date: Date()))
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<GateWidgetEntry>) -> Void) {
        let timeline = Timeline(entries: [GateWidgetEntry(date: Date())], policy: .never)
        completion(timeline)
    }
}

// MARK: - Home Screen Quick Trigger Widgets (Zero App Group; openAppWhenRun executes in main app)

struct GateQuickCh1Widget: Widget {
    let kind: String = "com.mjgate.widget.ch1"

    var body: some WidgetConfiguration {
        StaticConfiguration(kind: kind, provider: GateWidgetProvider()) { _ in
            SingleChannelWidgetView(
                channel: 1,
                title: "通道 1",
                symbol: "door.garage.open",
                intent: TriggerChannel1Intent()
            )
            .containerBackground(for: .widget) {
                GateWidgetBackground()
            }
        }
        .configurationDisplayName("MJGate 通道 1")
        .description("一键打开 MJGate 并触发当前设备通道 1。")
        .supportedFamilies([.systemSmall])
    }
}

struct GateQuickCh2Widget: Widget {
    let kind: String = "com.mjgate.widget.ch2"

    var body: some WidgetConfiguration {
        StaticConfiguration(kind: kind, provider: GateWidgetProvider()) { _ in
            SingleChannelWidgetView(
                channel: 2,
                title: "通道 2",
                symbol: "door.left.hand.open",
                intent: TriggerChannel2Intent()
            )
            .containerBackground(for: .widget) {
                GateWidgetBackground()
            }
        }
        .configurationDisplayName("MJGate 通道 2")
        .description("一键打开 MJGate 并触发当前设备通道 2。")
        .supportedFamilies([.systemSmall])
    }
}

struct GateQuickDualWidget: Widget {
    let kind: String = "com.mjgate.widget.dual"

    var body: some WidgetConfiguration {
        StaticConfiguration(kind: kind, provider: GateWidgetProvider()) { _ in
            DualChannelWidgetView()
                .containerBackground(for: .widget) {
                    GateWidgetBackground()
                }
        }
        .configurationDisplayName("MJGate 双通道")
        .description("桌面快捷控制当前设备的通道 1 与通道 2。")
        .supportedFamilies([.systemMedium])
    }
}

// MARK: - iOS 18+ Control Center / Lock Screen Controls

@available(iOS 18.0, *)
struct GateCh1ControlWidget: ControlWidget {
    let kind: String = "com.mjgate.control.ch1"

    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(kind: kind) {
            ControlWidgetButton(action: TriggerChannel1Intent()) {
                Label("通道 1", systemImage: "door.garage.open")
            }
        }
        .displayName("MJGate 通道 1")
        .description("从控制中心或锁屏一键拉起 MJGate 触发通道 1。")
    }
}

@available(iOS 18.0, *)
struct GateCh2ControlWidget: ControlWidget {
    let kind: String = "com.mjgate.control.ch2"

    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(kind: kind) {
            ControlWidgetButton(action: TriggerChannel2Intent()) {
                Label("通道 2", systemImage: "door.left.hand.open")
            }
        }
        .displayName("MJGate 通道 2")
        .description("从控制中心或锁屏一键拉起 MJGate 触发通道 2。")
    }
}

// MARK: - Calm Monochrome Widget Views

private struct GateWidgetBackground: View {
    @Environment(\.colorScheme) private var colorScheme

    var body: some View {
        if colorScheme == .dark {
            Color(widgetHex: 0x161719)
        } else {
            Color(widgetHex: 0xF5F5F7)
        }
    }
}

private struct SingleChannelWidgetView<I: AppIntent>: View {
    @Environment(\.colorScheme) private var colorScheme
    let channel: Int
    let title: String
    let symbol: String
    let intent: I

    var body: some View {
        let circleFill = colorScheme == .dark ? Color.white : Color(widgetHex: 0x131314)
        let iconInk = colorScheme == .dark ? Color(widgetHex: 0x131314) : Color.white

        Button(intent: intent) {
            VStack(spacing: 10) {
                HStack {
                    Text("MJGate")
                        .font(.caption2.weight(.semibold))
                        .foregroundStyle(.secondary)
                    Spacer()
                    Text("CH\(channel)")
                        .font(.system(size: 10, weight: .bold, design: .rounded))
                        .foregroundStyle(.secondary)
                }

                Spacer(minLength: 0)

                ZStack {
                    Circle()
                        .fill(circleFill)
                        .frame(width: 56, height: 56)
                        .shadow(color: Color.black.opacity(colorScheme == .dark ? 0.35 : 0.14), radius: 8, y: 3)
                    Image(systemName: symbol)
                        .font(.system(size: 23, weight: .semibold))
                        .foregroundStyle(iconInk)
                }

                Text(title)
                    .font(.system(size: 14, weight: .semibold, design: .rounded))
                    .foregroundStyle(.primary)
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

private struct DualChannelWidgetView: View {
    @Environment(\.colorScheme) private var colorScheme

    var body: some View {
        VStack(spacing: 10) {
            HStack {
                Text("MJGate")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                Spacer()
                Text("点击拉起触发")
                    .font(.caption2)
                    .foregroundStyle(.tertiary)
            }

            HStack(spacing: 12) {
                channelTile(channel: 1, title: "通道 1", symbol: "door.garage.open", intent: TriggerChannel1Intent())
                channelTile(channel: 2, title: "通道 2", symbol: "door.left.hand.open", intent: TriggerChannel2Intent())
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private func channelTile<I: AppIntent>(channel: Int, title: String, symbol: String, intent: I) -> some View {
        let tileBg = colorScheme == .dark ? Color(widgetHex: 0x222326) : Color.white
        let circleFill = colorScheme == .dark ? Color.white : Color(widgetHex: 0x131314)
        let iconInk = colorScheme == .dark ? Color(widgetHex: 0x131314) : Color.white

        return Button(intent: intent) {
            VStack(spacing: 8) {
                ZStack {
                    Circle()
                        .fill(circleFill)
                        .frame(width: 48, height: 48)
                        .shadow(color: Color.black.opacity(colorScheme == .dark ? 0.30 : 0.12), radius: 6, y: 2)
                    Image(systemName: symbol)
                        .font(.system(size: 20, weight: .semibold))
                        .foregroundStyle(iconInk)
                }
                Text(title)
                    .font(.system(size: 13, weight: .semibold, design: .rounded))
                    .foregroundStyle(.primary)
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(tileBg, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
            .overlay {
                RoundedRectangle(cornerRadius: 18, style: .continuous)
                    .strokeBorder(Color.primary.opacity(colorScheme == .dark ? 0.08 : 0.06), lineWidth: 0.7)
            }
            .contentShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
        }
        .buttonStyle(.plain)
        .accessibilityLabel("触发通道 \(channel)")
    }
}

private extension Color {
    init(widgetHex: UInt32) {
        self.init(
            .sRGB,
            red: Double((widgetHex >> 16) & 0xFF) / 255.0,
            green: Double((widgetHex >> 8) & 0xFF) / 255.0,
            blue: Double(widgetHex & 0xFF) / 255.0,
            opacity: 1.0
        )
    }
}
