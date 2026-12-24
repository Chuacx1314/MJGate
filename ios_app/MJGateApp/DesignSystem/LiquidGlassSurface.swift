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
    static let mjCharcoal = Color(hex: 0x131314)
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
        if let tint { g = g.tint(tint) }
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
        if let tint { g = g.tint(tint) }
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
    func adaptiveProminentGlassButton() -> some View {
        if #available(iOS 26.0, *) {
            self.buttonStyle(.glassProminent)
        } else {
            self.buttonStyle(.borderedProminent)
        }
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
