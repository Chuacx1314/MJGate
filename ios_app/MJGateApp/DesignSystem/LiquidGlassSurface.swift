import MJGateCore
import SwiftUI

// MARK: - Color Helpers

extension Color {
    init(hex: UInt32, alpha: Double = 1.0) {
        self.init(
            .sRGB,
            red: Double((hex >> 16) & 0xFF) / 255.0,
            green: Double((hex >> 8) & 0xFF) / 255.0,
            blue: Double(hex & 0xFF) / 255.0,
            opacity: alpha
        )
    }

    static let mjSage = Color(hex: 0x6DD58C)
    static let mjAmber = Color(hex: 0xE2A03F)
    static let mjCoral = Color(hex: 0xE56B6F)
    static let mjRemoteBlue = Color(hex: 0x7FB2D4)
    static let mjApCyan = Color(hex: 0x5EC4C4)
    static let mjRemoteLavender = Color(hex: 0xB497F0)
    static let mjCharcoal = Color(hex: 0x131314)

    /// High-contrast adaptive text colors meeting WCAG AA in both Light and Dark mode.
    static let mjSageText = Color(UIColor { tc in
        tc.userInterfaceStyle == .dark
            ? UIColor(red: 0x6D / 255.0, green: 0xD5 / 255.0, blue: 0x8C / 255.0, alpha: 1.0)
            : UIColor(red: 0x1B / 255.0, green: 0x7A / 255.0, blue: 0x3D / 255.0, alpha: 1.0)
    })
    static let mjAmberText = Color(UIColor { tc in
        tc.userInterfaceStyle == .dark
            ? UIColor(red: 0xE2 / 255.0, green: 0xA0 / 255.0, blue: 0x3F / 255.0, alpha: 1.0)
            : UIColor(red: 0x8F / 255.0, green: 0x5A / 255.0, blue: 0x08 / 255.0, alpha: 1.0)
    })
    static let mjCoralText = Color(UIColor { tc in
        tc.userInterfaceStyle == .dark
            ? UIColor(red: 0xE5 / 255.0, green: 0x6B / 255.0, blue: 0x6F / 255.0, alpha: 1.0)
            : UIColor(red: 0xB4 / 255.0, green: 0x2F / 255.0, blue: 0x34 / 255.0, alpha: 1.0)
    })

    /// Android v2.3.10 unified per-link semantic color mapping.
    static func mjLinkColor(for link: TransportLink) -> Color {
        switch link {
        case .lan: return .mjSage
        case .ble: return .mjRemoteBlue
        case .ap: return .mjApCyan
        case .remote: return .mjRemoteLavender
        case .offline: return .secondary.opacity(0.55)
        }
    }
}

enum SensitivePasteboard {
    static func copy(_ secret: String, expirationSeconds: TimeInterval = 120) {
        UIPasteboard.general.setItems(
            [["public.utf8-plain-text": secret]],
            options: [
                .localOnly: true,
                .expirationDate: Date().addingTimeInterval(expirationSeconds)
            ]
        )
    }
}

// MARK: - Adaptive Ambient Canvas (for Liquid Glass refraction depth)

struct AmbientCanvasBackground: View {
    @Environment(\.colorScheme) private var colorScheme

    var body: some View {
        ZStack {
            if colorScheme == .dark {
                Color(hex: 0x111214)
                RadialGradient(
                    colors: [Color.white.opacity(0.055), Color.clear],
                    center: .topLeading,
                    startRadius: 20,
                    endRadius: 520
                )
                RadialGradient(
                    colors: [Color.mjRemoteBlue.opacity(0.055), Color.clear],
                    center: .bottomTrailing,
                    startRadius: 20,
                    endRadius: 480
                )
            } else {
                Color(uiColor: .systemGroupedBackground)
                RadialGradient(
                    colors: [Color.white.opacity(0.9), Color.clear],
                    center: .topLeading,
                    startRadius: 10,
                    endRadius: 520
                )
                RadialGradient(
                    colors: [Color.mjRemoteBlue.opacity(0.08), Color.clear],
                    center: .bottomTrailing,
                    startRadius: 20,
                    endRadius: 500
                )
            }
        }
        .ignoresSafeArea()
    }
}

// MARK: - Liquid Glass (iOS 26+) with Native Material Fallback (iOS 17–18)

struct AdaptiveGlassCardModifier: ViewModifier {
    @Environment(\.colorScheme) private var colorScheme
    let cornerRadius: CGFloat
    let tint: Color?
    let interactive: Bool

    func body(content: Content) -> some View {
        if #available(iOS 26.0, *) {
            content
                .glassEffect(
                    glassSpec(),
                    in: RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                )
        } else {
            let shape = RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
            content
                .background {
                    shape
                        .fill(.regularMaterial)
                        .overlay {
                            if let tint {
                                shape.fill(tint.opacity(colorScheme == .dark ? 0.14 : 0.10))
                            }
                        }
                        .overlay {
                            // Subtle specular rim highlight mimicking physical glass edge
                            shape.strokeBorder(
                                LinearGradient(
                                    colors: colorScheme == .dark
                                        ? [Color.white.opacity(0.18), Color.white.opacity(0.04)]
                                        : [Color.white.opacity(0.9), Color.black.opacity(0.06)],
                                    startPoint: .topLeading,
                                    endPoint: .bottomTrailing
                                ),
                                lineWidth: 0.75
                            )
                        }
                        .shadow(color: Color.black.opacity(colorScheme == .dark ? 0.34 : 0.08), radius: 18, x: 0, y: 8)
                        .shadow(color: Color.black.opacity(colorScheme == .dark ? 0.20 : 0.04), radius: 3, x: 0, y: 1)
                }
        }
    }

    @available(iOS 26.0, *)
    private func glassSpec() -> Glass {
        var g = Glass.regular
        // Always apply translucent alpha so iOS 26 Liquid Glass never turns into a solid opaque block.
        if let tint { g = g.tint(tint.opacity(colorScheme == .dark ? 0.18 : 0.12)) }
        if interactive { g = g.interactive() }
        return g
    }
}

struct AdaptiveGlassCapsuleModifier: ViewModifier {
    @Environment(\.colorScheme) private var colorScheme
    let tint: Color?
    let interactive: Bool

    func body(content: Content) -> some View {
        if #available(iOS 26.0, *) {
            content
                .glassEffect(glassSpec(), in: .capsule)
        } else {
            content
                .background {
                    Capsule()
                        .fill(.ultraThinMaterial)
                        .overlay {
                            if let tint {
                                Capsule().fill(tint.opacity(colorScheme == .dark ? 0.16 : 0.12))
                            }
                        }
                        .overlay {
                            Capsule().strokeBorder(
                                colorScheme == .dark ? Color.white.opacity(0.14) : Color.black.opacity(0.08),
                                lineWidth: 0.6
                            )
                        }
                        .shadow(color: Color.black.opacity(colorScheme == .dark ? 0.28 : 0.07), radius: 10, x: 0, y: 4)
                }
        }
    }

    @available(iOS 26.0, *)
    private func glassSpec() -> Glass {
        var g = Glass.regular
        if let tint { g = g.tint(tint.opacity(colorScheme == .dark ? 0.22 : 0.14)) }
        if interactive { g = g.interactive() }
        return g
    }
}

struct AdaptiveGlassContainer<Content: View>: View {
    let spacing: CGFloat
    @ViewBuilder let content: Content

    init(spacing: CGFloat = 12, @ViewBuilder content: () -> Content) {
        self.spacing = spacing
        self.content = content()
    }

    var body: some View {
        if #available(iOS 26.0, *) {
            GlassEffectContainer(spacing: spacing) {
                content
            }
        } else {
            content
        }
    }
}

extension View {
    func adaptiveGlassCard(cornerRadius: CGFloat = 28, tint: Color? = nil, interactive: Bool = false) -> some View {
        modifier(AdaptiveGlassCardModifier(cornerRadius: cornerRadius, tint: tint, interactive: interactive))
    }

    func adaptiveGlassCapsule(tint: Color? = nil, interactive: Bool = false) -> some View {
        modifier(AdaptiveGlassCapsuleModifier(tint: tint, interactive: interactive))
    }

    @ViewBuilder
    func adaptiveGlassButton() -> some View {
        if #available(iOS 26.0, *) {
            self.buttonStyle(.glass)
        } else {
            self.buttonStyle(.bordered)
        }
    }
}

/// High-contrast primary pill button guaranteeing legible label ink inside iOS 26+
/// `.glassProminent` and iOS 17–18 `.borderedProminent` in both Light and Dark mode.
struct PrimaryGlassButton<Label: View>: View {
    @Environment(\.colorScheme) private var colorScheme
    let action: () -> Void
    @ViewBuilder let label: Label

    var body: some View {
        let ink: Color = (colorScheme == .dark) ? .mjCharcoal : .white
        let fill: Color = (colorScheme == .dark) ? .white : .mjCharcoal
        Button(action: action) {
            label
                .fontWeight(.semibold)
                .foregroundStyle(ink)
                .padding(.horizontal, 8)
                .padding(.vertical, 3)
        }
        .tint(fill)
        .modifier(ProminentStyleOnly())
    }
}

private struct ProminentStyleOnly: ViewModifier {
    func body(content: Content) -> some View {
        if #available(iOS 26.0, *) {
            content.buttonStyle(.glassProminent)
        } else {
            content.buttonStyle(.borderedProminent)
        }
    }
}

// MARK: - Gate Icon Renderer (SF Symbols first + 4 custom vectors)

struct GateIconView: View {
    let iconId: String
    let channel: Int
    var size: CGFloat = 34

    var body: some View {
        let item = GateIconCatalog.item(for: iconId, defaultChannel: channel)
        if let sf = item.sfSymbol {
            Image(systemName: sf)
                .font(.system(size: size * 0.88, weight: .semibold))
                .symbolRenderingMode(.monochrome)
        } else {
            Image(item.id)
                .renderingMode(.template)
                .resizable()
                .scaledToFit()
                .frame(width: size, height: size)
        }
    }
}
