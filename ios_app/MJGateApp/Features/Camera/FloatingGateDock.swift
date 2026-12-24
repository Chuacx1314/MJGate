import MJGateCore
import SwiftUI

/// Redesigned Apple-first floating gate dock for fullscreen camera monitoring.
/// - Expanded: 64pt vertical glass capsule (drag grip + directional collapse chevron + CH1/CH2)
/// - Collapsed: 28x56pt flush edge-peek tab with inward chevron (zero clutter, generous tap target)
/// - Dragging: 1:1 finger tracking in explicit named coordinate space (no `.local` feedback loop)
/// - Smart magnetic drop: free-drop anywhere inside safe area; <=44pt from edge snaps flush
/// - Idle dimming: softly dims to 72% (expanded) / 55% (tab) when video controls auto-hide
struct FloatingGateDock: View {
    @Environment(AppModel.self) private var appModel

    let device: GateDeviceProfile
    let canvasSize: CGSize
    let safeInsets: EdgeInsets
    let coordinateSpaceName: String
    let isIdleDimmed: Bool
    let onInteract: () -> Void

    @State private var placement = DockPlacement()
    @State private var didLoadPlacement = false
    @State private var dragStartCenter: CGPoint?
    @State private var dragTranslation: CGSize = .zero
    @State private var expandedSize: CGSize = CGSize(
        width: FloatingDockMath.expandedWidth,
        height: FloatingDockMath.expandedHeight
    )
    @State private var tempAwake = false
    @State private var awakeTask: Task<Void, Never>?
    @State private var holdingChannels: Set<Int> = []

    private var dockSafe: DockSafeInsets {
        DockSafeInsets(
            leading: Double(safeInsets.leading),
            trailing: Double(safeInsets.trailing),
            top: Double(safeInsets.top),
            bottom: Double(safeInsets.bottom)
        )
    }

    private var canvasW: Double { Double(max(canvasSize.width, 1)) }
    private var canvasH: Double { Double(max(canvasSize.height, 1)) }

    private var activeItemSize: CGSize {
        if placement.isExpanded {
            return expandedSize
        }
        return CGSize(width: FloatingDockMath.tabWidth, height: FloatingDockMath.tabHeight)
    }

    private var restCenter: CGPoint {
        if placement.isExpanded {
            let pt = FloatingDockMath.expandedCenter(
                placement: placement,
                itemWidth: Double(expandedSize.width),
                itemHeight: Double(expandedSize.height),
                canvasWidth: canvasW,
                canvasHeight: canvasH,
                safeInsets: dockSafe
            )
            return CGPoint(x: pt.x, y: pt.y)
        } else {
            let pt = FloatingDockMath.collapsedTabCenter(
                dockedRight: placement.dockedRight,
                yFraction: placement.yFraction,
                tabWidth: FloatingDockMath.tabWidth,
                tabHeight: FloatingDockMath.tabHeight,
                canvasWidth: canvasW,
                canvasHeight: canvasH,
                safeInsets: dockSafe
            )
            return CGPoint(x: pt.x, y: pt.y)
        }
    }

    private var isDragging: Bool { dragStartCenter != nil }

    private var displayCenter: CGPoint {
        guard let start = dragStartCenter else { return restCenter }
        let rawX = Double(start.x + dragTranslation.width)
        let rawY = Double(start.y + dragTranslation.height)
        let clamped = FloatingDockMath.clampCenter(
            x: rawX,
            y: rawY,
            itemWidth: Double(activeItemSize.width),
            itemHeight: Double(activeItemSize.height),
            canvasWidth: canvasW,
            canvasHeight: canvasH,
            safeInsets: dockSafe,
            edgeMargin: placement.isExpanded ? FloatingDockMath.defaultEdgeMargin : 0
        )
        return CGPoint(x: clamped.x, y: clamped.y)
    }

    /// Always points toward the nearer screen edge during both resting and live dragging.
    private var liveNearestRight: Bool {
        if isDragging {
            return FloatingDockMath.nearestEdgeIsRight(centerX: Double(displayCenter.x), canvasWidth: canvasW)
        }
        return placement.dockedRight
    }

    private var effectiveOpacity: Double {
        if isDragging || tempAwake || !isIdleDimmed {
            return 1.0
        }
        return placement.isExpanded ? 0.72 : 0.55
    }

    var body: some View {
        Group {
            if placement.isExpanded {
                expandedCapsule
                    .transition(
                        .scale(scale: 0.72, anchor: liveNearestRight ? .trailing : .leading)
                            .combined(with: .opacity)
                    )
            } else {
                collapsedEdgeTab
                    .transition(
                        .scale(scale: 0.85, anchor: liveNearestRight ? .trailing : .leading)
                            .combined(with: .opacity)
                    )
            }
        }
        .scaleEffect(isDragging ? 1.04 : 1.0)
        .animation(.easeOut(duration: 0.14), value: isDragging)
        .opacity(effectiveOpacity)
        .animation(.easeInOut(duration: 0.22), value: effectiveOpacity)
        // Attach dragGesture BEFORE .position() so hit testing stays strictly on the dock,
        // never stealing taps/zooms from the fullscreen video canvas!
        .gesture(dragGesture)
        .position(displayCenter)
        .onAppear {
            if !didLoadPlacement {
                didLoadPlacement = true
                placement = appModel.store.floatingDockPlacement
            }
        }
        .onDisappear {
            awakeTask?.cancel()
            for ch in holdingChannels {
                appModel.holdStop(ch)
            }
            holdingChannels.removeAll()
        }
    }

    // MARK: - Expanded Vertical Capsule

    private var expandedCapsule: some View {
        VStack(spacing: 8) {
            // Top grip bar + explicit full-hit-area directional collapse button
            Button {
                HapticsManager.shared.selection()
                wakeTemporarily()
                collapseToNearestEdge()
            } label: {
                VStack(spacing: 4) {
                    Capsule()
                        .fill(Color.white.opacity(0.38))
                        .frame(width: 24, height: 3.5)
                    Image(systemName: liveNearestRight ? "chevron.right" : "chevron.left")
                        .font(.system(size: 11, weight: .bold))
                        .foregroundStyle(.white.opacity(0.88))
                }
                .frame(width: 52, height: 30)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("收起悬浮门控")

            gateButton(ch: 1, visual: appModel.ch1Visual)
            gateButton(ch: 2, visual: appModel.ch2Visual)
        }
        .padding(.horizontal, 8)
        .padding(.top, 6)
        .padding(.bottom, 10)
        .frame(width: FloatingDockMath.expandedWidth)
        .background {
            dockBackground(shape: RoundedRectangle(cornerRadius: 28, style: .continuous))
        }
        .shadow(color: .black.opacity(isDragging ? 0.42 : 0.28), radius: isDragging ? 18 : 10, y: isDragging ? 8 : 4)
        .background {
            GeometryReader { proxy in
                Color.clear
                    .onAppear { updateMeasuredSize(proxy.size) }
                    .onChange(of: proxy.size) { _, next in updateMeasuredSize(next) }
            }
        }
    }

    // MARK: - Collapsed Flush Edge-Peek Tab

    private var collapsedEdgeTab: some View {
        let shape = tabShape(dockedRight: liveNearestRight, lifted: isDragging)
        return ZStack {
            dockBackground(shape: shape)
                .frame(width: FloatingDockMath.tabWidth, height: FloatingDockMath.tabHeight)
                .shadow(color: .black.opacity(isDragging ? 0.40 : 0.26), radius: isDragging ? 14 : 8, y: 3)

            // Inward-pointing chevron signaling "tap to pull out".
            Image(systemName: liveNearestRight ? "chevron.left" : "chevron.right")
                .font(.system(size: 13, weight: .bold))
                .foregroundStyle(.white.opacity(0.95))
        }
        .frame(width: FloatingDockMath.tabWidth, height: FloatingDockMath.tabHeight)
        // Keep visual tab 0pt flush against the safe edge while giving a generous thumb hit target.
        .contentShape(Rectangle().inset(by: -10))
        .onTapGesture {
            HapticsManager.shared.selection()
            wakeTemporarily()
            expandFromEdge()
        }
        .accessibilityLabel("展开悬浮门控")
    }

    private func tabShape(dockedRight: Bool, lifted: Bool) -> UnevenRoundedRectangle {
        if lifted {
            return UnevenRoundedRectangle(
                topLeadingRadius: 14,
                bottomLeadingRadius: 14,
                bottomTrailingRadius: 14,
                topTrailingRadius: 14,
                style: .continuous
            )
        }
        if dockedRight {
            return UnevenRoundedRectangle(
                topLeadingRadius: 16,
                bottomLeadingRadius: 16,
                bottomTrailingRadius: 0,
                topTrailingRadius: 0,
                style: .continuous
            )
        } else {
            return UnevenRoundedRectangle(
                topLeadingRadius: 0,
                bottomLeadingRadius: 0,
                bottomTrailingRadius: 16,
                topTrailingRadius: 16,
                style: .continuous
            )
        }
    }

    // Non-interactive Liquid Glass (iOS 26+) / Material (iOS 17–18) shell so drag & collapse gestures never fight system bounce.
    @ViewBuilder
    private func dockBackground<S: InsettableShape>(shape: S) -> some View {
        if #available(iOS 26.0, *) {
            Color.clear
                .glassEffect(Glass.regular.tint(Color.black.opacity(0.22)), in: shape)
        } else {
            shape
                .fill(.ultraThinMaterial)
                .overlay { shape.fill(Color.black.opacity(0.28)) }
                .overlay {
                    shape.strokeBorder(
                        LinearGradient(
                            colors: [Color.white.opacity(0.26), Color.white.opacity(0.08)],
                            startPoint: .topLeading,
                            endPoint: .bottomTrailing
                        ),
                        lineWidth: 0.75
                    )
                }
        }
    }

    // MARK: - Gate Button (tap + MOMENTARY_HOLD + unified v2.3.5 feedback)

    private func gateButton(ch: Int, visual: GateButtonVisualState) -> some View {
        let style = device.channelStyle(ch)
        let mode = device.channelMode(ch)
        let bg: Color = {
            switch visual {
            case .success: return .mjSage
            case .error: return .mjCoral
            case .cooldown: return Color(hex: 0x3C3F43)
            default: return style == .white ? .white : Color(hex: 0x282A2C)
            }
        }()
        let fg: Color = {
            switch visual {
            case .success: return .mjCharcoal
            case .error: return .white
            case .cooldown: return Color(hex: 0x9AA0A6)
            default: return style == .white ? .mjCharcoal : Color(hex: 0xE3E3E3)
            }
        }()
        let isHolding = holdingChannels.contains(ch)

        let coreLabel = VStack(spacing: 3) {
            GateIconView(iconId: device.channelIcon(ch), channel: ch, size: 20)
                .foregroundStyle(fg)
                .frame(width: 44, height: 44)
                .background(bg, in: Circle())
                .scaleEffect(isHolding ? 0.92 : (visual == .sending ? 0.94 : 1.0))
                .shadow(color: .black.opacity(0.28), radius: 4, y: 2)
                .animation(.easeInOut(duration: 0.16), value: visual)
            Text(device.channelLabel(ch))
                .font(.system(size: 10, weight: .medium))
                .foregroundStyle(.white.opacity(0.92))
                .lineLimit(1)
                .truncationMode(.tail)
                .frame(maxWidth: 52)
        }
        .contentShape(Rectangle())

        return Group {
            if mode == .momentaryHold {
                coreLabel
                    .gesture(
                        DragGesture(minimumDistance: 0)
                            .onChanged { _ in
                                if !holdingChannels.contains(ch) {
                                    holdingChannels.insert(ch)
                                    wakeTemporarily()
                                    appModel.holdStart(ch)
                                }
                            }
                            .onEnded { _ in
                                if holdingChannels.remove(ch) != nil {
                                    appModel.holdStop(ch)
                                }
                            }
                    )
            } else {
                Button {
                    wakeTemporarily()
                    appModel.requestTrigger(ch)
                } label: {
                    coreLabel
                }
                .buttonStyle(.plain)
            }
        }
        .accessibilityLabel(device.channelLabel(ch))
    }

    // MARK: - Gestures & Transitions

    private var dragGesture: some Gesture {
        DragGesture(minimumDistance: 6, coordinateSpace: .named(coordinateSpaceName))
            .onChanged { value in
                if dragStartCenter == nil {
                    dragStartCenter = restCenter
                    wakeTemporarily()
                }
                // Update directly without animation for zero-lag 1:1 finger tracking.
                dragTranslation = value.translation
            }
            .onEnded { value in
                let start = dragStartCenter ?? restCenter
                let endX = Double(start.x + value.translation.width)
                let endY = Double(start.y + value.translation.height)
                // Use modest velocity projection for snappy flick-to-edge feel.
                let projX = Double(start.x + value.predictedEndTranslation.width * 0.35 + value.translation.width * 0.65)
                let next = FloatingDockMath.resolveDropPlacement(
                    isExpanded: placement.isExpanded,
                    predictedX: placement.isExpanded ? endX : projX,
                    finalY: endY,
                    itemWidth: Double(activeItemSize.width),
                    itemHeight: Double(activeItemSize.height),
                    canvasWidth: canvasW,
                    canvasHeight: canvasH,
                    safeInsets: dockSafe
                )
                withAnimation(.spring(response: 0.30, dampingFraction: 0.80)) {
                    placement = next
                    dragStartCenter = nil
                    dragTranslation = .zero
                }
                appModel.store.floatingDockPlacement = next
                wakeTemporarily()
            }
    }

    private func collapseToNearestEdge() {
        let nearestRight = FloatingDockMath.nearestEdgeIsRight(centerX: Double(restCenter.x), canvasWidth: canvasW)
        let next = DockPlacement(
            isExpanded: false,
            dockedRight: nearestRight,
            isSnappedToEdge: true,
            xFraction: nearestRight ? 1.0 : 0.0,
            yFraction: placement.yFraction
        )
        withAnimation(.spring(response: 0.24, dampingFraction: 0.86)) {
            placement = next
        }
        appModel.store.floatingDockPlacement = next
    }

    private func expandFromEdge() {
        let next = DockPlacement(
            isExpanded: true,
            dockedRight: placement.dockedRight,
            isSnappedToEdge: true,
            xFraction: placement.dockedRight ? 1.0 : 0.0,
            yFraction: placement.yFraction
        )
        withAnimation(.spring(response: 0.28, dampingFraction: 0.80)) {
            placement = next
        }
        appModel.store.floatingDockPlacement = next
    }

    private func updateMeasuredSize(_ size: CGSize) {
        if size.width > 20 && size.height > 60 {
            expandedSize = size
        }
    }

    private func wakeTemporarily() {
        onInteract()
        tempAwake = true
        awakeTask?.cancel()
        awakeTask = Task {
            try? await Task.sleep(for: .milliseconds(2500))
            guard !Task.isCancelled else { return }
            withAnimation(.easeInOut(duration: 0.25)) {
                tempAwake = false
            }
        }
    }
}
