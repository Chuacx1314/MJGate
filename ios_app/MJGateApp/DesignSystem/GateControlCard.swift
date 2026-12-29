import MJGateCore
import SwiftUI

enum GateButtonVisualState: Equatable {
    case idle
    case sending
    case success
    case error
    case cooldown
}

/// Zero-jump overlay gate card (v2.3.5) with Apple HIG shadows, Liquid Glass / Material depth,
/// smooth sage-green/coral-red state transitions, and MOMENTARY_HOLD support.
struct GateControlCard: View {
    let channel: Int
    let title: String
    let iconId: String
    let circleStyle: ButtonCircleStyle
    let mode: RelayMode
    let visualState: GateButtonVisualState
    var successColor: Color = .mjSage
    let badgeText: String?
    let onTap: () -> Void
    let onHoldStart: () -> Void
    let onHoldStop: () -> Void

    @Environment(\.colorScheme) private var colorScheme
    @State private var pulseActive = false
    @State private var popScale: CGFloat = 1.0
    @State private var shakeOffset: CGFloat = 0
    @GestureState private var isPressing = false
    @State private var holdStarted = false
    @State private var animTask: Task<Void, Never>?

    var body: some View {
        Group {
            if mode == .momentaryHold {
                cardBody
                    .gesture(holdGesture)
            } else {
                Button(action: onTap) {
                    cardBody
                }
                .buttonStyle(GateCardPressStyle())
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("\(title)\(badgeText.map { "，\($0)" } ?? "")")
        .accessibilityAddTraits(.isButton)
        .accessibilityAction {
            if mode != .momentaryHold { onTap() }
        }
        .onChange(of: visualState) { _, next in
            handleStateTransition(next)
        }
        .onChange(of: isPressing) { _, pressing in
            if pressing && !holdStarted && mode == .momentaryHold {
                holdStarted = true
                onHoldStart()
            } else if !pressing && holdStarted {
                holdStarted = false
                onHoldStop()
            }
        }
        .onDisappear {
            animTask?.cancel()
            if holdStarted {
                holdStarted = false
                onHoldStop()
            }
        }
    }

    private var cardBody: some View {
        ZStack(alignment: .topTrailing) {
            // Centered inner stack is permanently locked (zero vertical shift when badge appears).
            VStack(spacing: 18) {
                circleButton
                Text(title)
                    .font(.system(size: 19, weight: .semibold, design: .rounded))
                    .foregroundStyle(.primary)
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .padding(24)

            if let badgeText, !badgeText.isEmpty {
                let badgeTint: Color? = (visualState == .cooldown) ? nil : successColor
                let badgeInk: Color = {
                    if visualState == .cooldown { return .secondary }
                    return colorScheme == .dark ? successColor : .primary
                }()
                Text(badgeText)
                    .font(.caption.weight(.semibold))
                    .monospacedDigit()
                    .foregroundStyle(badgeInk)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .adaptiveGlassCapsule(tint: badgeTint)
                    .padding(16)
                    .transition(.opacity.combined(with: .scale(scale: 0.9)))
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .adaptiveGlassCard(cornerRadius: 28, tint: cardTint, interactive: true)
        .contentShape(RoundedRectangle(cornerRadius: 28, style: .continuous))
        .scaleEffect(mode == .momentaryHold && isPressing ? 0.978 : 1.0)
        .animation(.spring(response: 0.24, dampingFraction: 0.72), value: isPressing)
        .animation(.easeInOut(duration: 0.2), value: badgeText)
        .hoverEffect(.highlight)
    }

    private var holdGesture: some Gesture {
        DragGesture(minimumDistance: 0)
            .updating($isPressing) { _, state, _ in
                state = true
            }
    }

    private var circleButton: some View {
        let colors = currentPalette
        let circleSize: CGFloat = 94
        return ZStack {
            Circle()
                .fill(colors.bg)
                .shadow(color: colors.shadow, radius: visualState == .success ? 18 : 12, x: 0, y: 6)
                .overlay {
                    Circle()
                        .strokeBorder(colors.rim, lineWidth: 0.8)
                }

            GateIconView(iconId: iconId, channel: channel, size: 38)
                .foregroundStyle(colors.fg)
        }
        .frame(width: circleSize, height: circleSize)
        .scaleEffect(visualState == .sending ? (pulseActive ? 0.93 : 1.0) : popScale)
        .offset(x: shakeOffset)
        .animation(.easeInOut(duration: 0.18), value: visualState)
    }

    private var cardTint: Color? {
        switch visualState {
        case .success: return successColor
        case .error: return .mjCoral
        default: return nil
        }
    }

    private var currentPalette: (bg: Color, fg: Color, rim: Color, shadow: Color) {
        switch visualState {
        case .sending:
            if circleStyle == .white {
                let bg = pulseActive ? Color(hex: 0xDADCE0) : Color.white
                return (bg, Color(hex: 0x131314), Color.white.opacity(0.6), Color.black.opacity(colorScheme == .dark ? 0.35 : 0.12))
            } else {
                let bg = pulseActive ? Color(hex: 0x42464B) : Color(hex: 0x282A2C)
                return (bg, Color.white, Color.white.opacity(0.18), Color.black.opacity(0.35))
            }
        case .success:
            return (successColor, Color(hex: 0x131314), Color.white.opacity(0.35), successColor.opacity(0.45))
        case .error:
            return (.mjCoral, .white, Color.white.opacity(0.28), Color.mjCoral.opacity(0.42))
        case .cooldown:
            if colorScheme == .dark {
                return (Color(hex: 0x3C3F43), Color(hex: 0x9AA0A6), Color.white.opacity(0.08), Color.black.opacity(0.22))
            } else {
                return (Color(hex: 0xE1E3E6), Color(hex: 0x5F6368), Color.black.opacity(0.06), Color.black.opacity(0.08))
            }
        case .idle:
            if circleStyle == .white {
                return (.white, Color(hex: 0x131314), Color.black.opacity(colorScheme == .dark ? 0.0 : 0.06), Color.black.opacity(colorScheme == .dark ? 0.36 : 0.12))
            } else {
                return (Color(hex: 0x282A2C), Color(hex: 0xE3E3E3), Color.white.opacity(0.14), Color.black.opacity(0.34))
            }
        }
    }

    private func handleStateTransition(_ next: GateButtonVisualState) {
        animTask?.cancel()
        animTask = nil
        switch next {
        case .sending:
            pulseActive = false
            withAnimation(.easeInOut(duration: 0.52).repeatForever(autoreverses: true)) {
                pulseActive = true
            }
        case .success:
            pulseActive = false
            popScale = 1.0
            withAnimation(.spring(response: 0.22, dampingFraction: 0.5)) {
                popScale = 1.06
            }
            animTask = Task { @MainActor in
                try? await Task.sleep(for: .milliseconds(180))
                guard !Task.isCancelled else { return }
                withAnimation(.easeOut(duration: 0.20)) {
                    popScale = 1.0
                }
            }
        case .error:
            pulseActive = false
            popScale = 1.0
            animTask = Task { @MainActor in
                let offsets: [CGFloat] = [-5, 5, -3.5, 3.5, -1.5, 0]
                for x in offsets {
                    guard !Task.isCancelled else { return }
                    withAnimation(.linear(duration: 0.045)) {
                        shakeOffset = x
                    }
                    try? await Task.sleep(for: .milliseconds(45))
                }
                shakeOffset = 0
            }
        default:
            withAnimation(.easeInOut(duration: 0.28)) {
                pulseActive = false
                popScale = 1.0
                shakeOffset = 0
            }
        }
    }
}

private struct GateCardPressStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? 0.974 : 1.0)
            .animation(.spring(response: 0.22, dampingFraction: 0.72), value: configuration.isPressed)
    }
}
