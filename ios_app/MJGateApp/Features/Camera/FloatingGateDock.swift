import MJGateCore
import SwiftUI
import UIKit

/// UIKit-driven floating gate dock (`UIPanGestureRecognizer` mutating `center` directly at 120Hz).
/// Eliminates all SwiftUI `DragGesture` / `.position()` teleport & gesture-conflict issues while
/// preserving crisp Liquid Glass visuals, smart 44pt magnetic snap, flush 28x56pt edge-peek tab,
/// nearest-edge chevron direction, persistence, and idle dimming.
struct FloatingGateDock: UIViewRepresentable {
    @Environment(AppModel.self) private var appModel

    let device: GateDeviceProfile
    let safeInsets: EdgeInsets
    let isIdleDimmed: Bool
    let onInteract: () -> Void

    func makeUIView(context: Context) -> PassthroughDockHostView {
        let host = PassthroughDockHostView(
            initialPlacement: appModel.store.floatingDockPlacement,
            onPlacementChanged: { next in
                appModel.store.floatingDockPlacement = next
            },
            onInteract: onInteract
        )
        host.configure(
            appModel: appModel,
            device: device,
            safeInsets: safeInsets,
            isIdleDimmed: isIdleDimmed
        )
        return host
    }

    func updateUIView(_ uiView: PassthroughDockHostView, context: Context) {
        uiView.onInteract = onInteract
        uiView.configure(
            appModel: appModel,
            device: device,
            safeInsets: safeInsets,
            isIdleDimmed: isIdleDimmed
        )
    }
}

@MainActor
final class PassthroughDockHostView: UIView, UIGestureRecognizerDelegate {
    let dockContainer = UIView()
    private var hostingController: UIHostingController<DockContentView>?
    private var panGesture: UIPanGestureRecognizer!

    private var placement: DockPlacement
    private var safeInsets = DockSafeInsets()
    private var expandedSize = CGSize(width: FloatingDockMath.expandedWidth, height: FloatingDockMath.expandedHeight)
    private var isDragging = false
    private var isHoldingButton = false
    private var isIdleDimmed = false
    private var tempAwake = false
    private var awakeTask: Task<Void, Never>?
    private var dragStartCenter: CGPoint = .zero
    private var liveNearestRight = true
    private var hasPositionedOnce = false

    private weak var appModel: AppModel?
    private var currentDevice: GateDeviceProfile?
    private let onPlacementChanged: (DockPlacement) -> Void
    var onInteract: () -> Void

    init(
        initialPlacement: DockPlacement,
        onPlacementChanged: @escaping (DockPlacement) -> Void,
        onInteract: @escaping () -> Void
    ) {
        self.placement = initialPlacement
        self.liveNearestRight = initialPlacement.dockedRight
        self.onPlacementChanged = onPlacementChanged
        self.onInteract = onInteract
        super.init(frame: .zero)
        backgroundColor = .clear
        isOpaque = false

        dockContainer.backgroundColor = .clear
        dockContainer.isOpaque = false
        addSubview(dockContainer)

        let pan = UIPanGestureRecognizer(target: self, action: #selector(handlePan(_:)))
        pan.maximumNumberOfTouches = 1
        pan.delegate = self
        pan.cancelsTouchesInView = true
        dockContainer.addGestureRecognizer(pan)
        self.panGesture = pan
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    deinit {
        awakeTask?.cancel()
    }

    // Strictly pass through all touches outside the dock container so fullscreen zoom & tap work effortlessly.
    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        let local = dockContainer.convert(point, from: self)
        let hitPad: CGFloat = placement.isExpanded ? -4 : -12
        guard dockContainer.bounds.insetBy(dx: hitPad, dy: hitPad).contains(local) else {
            return nil
        }
        return super.hitTest(point, with: event)
    }

    func configure(
        appModel: AppModel,
        device: GateDeviceProfile,
        safeInsets: EdgeInsets,
        isIdleDimmed: Bool
    ) {
        self.appModel = appModel
        self.currentDevice = device
        let newSafe = DockSafeInsets(
            leading: Double(safeInsets.leading),
            trailing: Double(safeInsets.trailing),
            top: Double(safeInsets.top),
            bottom: Double(safeInsets.bottom)
        )
        let safeChanged = (newSafe != self.safeInsets)
        self.safeInsets = newSafe
        self.isIdleDimmed = isIdleDimmed

        let rootView = makeContentView(appModel: appModel, device: device)
        if let hc = hostingController {
            hc.rootView = rootView
        } else {
            let hc = UIHostingController(rootView: rootView)
            hc.view.backgroundColor = .clear
            hc.view.isOpaque = false
            hc.view.frame = dockContainer.bounds
            hc.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            dockContainer.addSubview(hc.view)
            self.hostingController = hc
        }

        if !isDragging {
            updateDockFrame(animated: safeChanged && hasPositionedOnce)
        }
        applyOpacity(animated: true)
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        if !isDragging && bounds.width > 1 && bounds.height > 1 {
            updateDockFrame(animated: false)
        }
    }

    private func makeContentView(appModel: AppModel, device: GateDeviceProfile) -> DockContentView {
        DockContentView(
            device: device,
            isExpanded: placement.isExpanded,
            dockedRight: liveNearestRight,
            isLifted: isDragging,
            ch1Visual: appModel.ch1Visual,
            ch2Visual: appModel.ch2Visual,
            ch1SuccessColor: Color.mjLinkColor(for: appModel.ch1LastLink ?? appModel.activeLink),
            ch2SuccessColor: Color.mjLinkColor(for: appModel.ch2LastLink ?? appModel.activeLink),
            onCollapse: { [weak self] in
                self?.collapseToNearestEdge()
            },
            onExpand: { [weak self] in
                self?.expandFromEdge()
            },
            onTrigger: { [weak self] ch in
                self?.wakeTemporarily()
                appModel.requestTrigger(ch)
            },
            onHoldChanged: { [weak self] ch, holding in
                guard let self else { return }
                self.isHoldingButton = holding
                if holding {
                    self.wakeTemporarily()
                    appModel.holdStart(ch)
                } else {
                    appModel.holdStop(ch)
                }
            },
            onMeasuredExpandedSize: { [weak self] size in
                guard let self, size.width > 20, size.height > 60 else { return }
                if abs(size.width - self.expandedSize.width) > 1 || abs(size.height - self.expandedSize.height) > 1 {
                    self.expandedSize = size
                    if !self.isDragging && self.placement.isExpanded {
                        self.updateDockFrame(animated: false)
                    }
                }
            }
        )
    }

    private var activeSize: CGSize {
        if placement.isExpanded {
            return expandedSize
        }
        return CGSize(width: FloatingDockMath.tabWidth, height: FloatingDockMath.tabHeight)
    }

    private func computeRestCenter() -> CGPoint {
        let w = Double(max(bounds.width, 1))
        let h = Double(max(bounds.height, 1))
        if placement.isExpanded {
            let pt = FloatingDockMath.expandedCenter(
                placement: placement,
                itemWidth: Double(expandedSize.width),
                itemHeight: Double(expandedSize.height),
                canvasWidth: w,
                canvasHeight: h,
                safeInsets: safeInsets
            )
            return CGPoint(x: pt.x, y: pt.y)
        } else {
            let pt = FloatingDockMath.collapsedTabCenter(
                dockedRight: placement.dockedRight,
                yFraction: placement.yFraction,
                tabWidth: FloatingDockMath.tabWidth,
                tabHeight: FloatingDockMath.tabHeight,
                canvasWidth: w,
                canvasHeight: h,
                safeInsets: safeInsets
            )
            return CGPoint(x: pt.x, y: pt.y)
        }
    }

    private func updateDockFrame(animated: Bool) {
        guard bounds.width > 1 && bounds.height > 1 else { return }
        let targetSize = activeSize
        let targetCenter = computeRestCenter()
        let apply = {
            self.dockContainer.bounds = CGRect(origin: .zero, size: targetSize)
            self.dockContainer.center = targetCenter
            self.hostingController?.view.frame = self.dockContainer.bounds
        }
        if animated {
            UIView.animate(
                withDuration: 0.34,
                delay: 0,
                usingSpringWithDamping: 0.80,
                initialSpringVelocity: 0.4,
                options: [.allowUserInteraction, .beginFromCurrentState]
            ) {
                apply()
            }
        } else {
            apply()
        }
        hasPositionedOnce = true
    }

    private func refreshHostingView() {
        guard let appModel, let dev = currentDevice else { return }
        hostingController?.rootView = makeContentView(appModel: appModel, device: dev)
    }

    private func applyOpacity(animated: Bool) {
        let targetAlpha: CGFloat = (isDragging || tempAwake || !isIdleDimmed)
            ? 1.0
            : (placement.isExpanded ? 0.72 : 0.55)
        if animated {
            UIView.animate(withDuration: 0.22, delay: 0, options: [.allowUserInteraction, .beginFromCurrentState]) {
                self.dockContainer.alpha = targetAlpha
            }
        } else {
            dockContainer.alpha = targetAlpha
        }
    }

    // MARK: - Native UIKit 120Hz Pan Gesture

    override func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
        if gestureRecognizer === panGesture {
            return !isHoldingButton
        }
        return super.gestureRecognizerShouldBegin(gestureRecognizer)
    }

    @objc private func handlePan(_ gr: UIPanGestureRecognizer) {
        guard bounds.width > 1 && bounds.height > 1 else { return }
        let t = gr.translation(in: self)

        switch gr.state {
        case .began:
            dockContainer.layer.removeAllAnimations()
            isDragging = true
            dragStartCenter = dockContainer.center
            wakeTemporarily()
            UIView.animate(withDuration: 0.14, delay: 0, options: [.allowUserInteraction, .beginFromCurrentState]) {
                self.dockContainer.transform = CGAffineTransform(scaleX: 1.04, y: 1.04)
            }
            refreshHostingView()

        case .changed:
            let size = activeSize
            let clamped = FloatingDockMath.clampCenter(
                x: Double(dragStartCenter.x + t.x),
                y: Double(dragStartCenter.y + t.y),
                itemWidth: Double(size.width),
                itemHeight: Double(size.height),
                canvasWidth: Double(bounds.width),
                canvasHeight: Double(bounds.height),
                safeInsets: safeInsets,
                edgeMargin: placement.isExpanded ? FloatingDockMath.defaultEdgeMargin : 0
            )
            // Direct Core Animation center assignment: 100% 1:1 finger tracking, zero lag, zero teleport!
            dockContainer.center = CGPoint(x: clamped.x, y: clamped.y)
            let nearest = FloatingDockMath.nearestEdgeIsRight(centerX: clamped.x, canvasWidth: Double(bounds.width))
            if nearest != liveNearestRight {
                liveNearestRight = nearest
                refreshHostingView()
            }

        case .ended, .cancelled, .failed:
            let size = activeSize
            let vel = gr.velocity(in: self)
            let endX = Double(dockContainer.center.x)
            let endY = Double(dockContainer.center.y)
            let projX = placement.isExpanded ? endX : (endX + Double(vel.x) * 0.12)
            let next = FloatingDockMath.resolveDropPlacement(
                isExpanded: placement.isExpanded,
                predictedX: projX,
                finalY: endY,
                itemWidth: Double(size.width),
                itemHeight: Double(size.height),
                canvasWidth: Double(bounds.width),
                canvasHeight: Double(bounds.height),
                safeInsets: safeInsets
            )
            isDragging = false
            placement = next
            liveNearestRight = next.dockedRight
            onPlacementChanged(next)
            refreshHostingView()

            let targetCenter = computeRestCenter()
            UIView.animate(
                withDuration: 0.36,
                delay: 0,
                usingSpringWithDamping: 0.78,
                initialSpringVelocity: 0.45,
                options: [.allowUserInteraction, .beginFromCurrentState]
            ) {
                self.dockContainer.transform = .identity
                self.dockContainer.center = targetCenter
            }
            wakeTemporarily()

        default:
            break
        }
    }

    private func collapseToNearestEdge() {
        HapticsManager.shared.selection()
        wakeTemporarily()
        let nearestRight = FloatingDockMath.nearestEdgeIsRight(
            centerX: Double(dockContainer.center.x),
            canvasWidth: Double(max(bounds.width, 1))
        )
        let next = DockPlacement(
            isExpanded: false,
            dockedRight: nearestRight,
            isSnappedToEdge: true,
            xFraction: nearestRight ? 1.0 : 0.0,
            yFraction: placement.yFraction
        )
        placement = next
        liveNearestRight = nearestRight
        onPlacementChanged(next)
        refreshHostingView()
        updateDockFrame(animated: true)
    }

    private func expandFromEdge() {
        HapticsManager.shared.selection()
        wakeTemporarily()
        let next = DockPlacement(
            isExpanded: true,
            dockedRight: placement.dockedRight,
            isSnappedToEdge: true,
            xFraction: placement.dockedRight ? 1.0 : 0.0,
            yFraction: placement.yFraction
        )
        placement = next
        liveNearestRight = next.dockedRight
        onPlacementChanged(next)
        refreshHostingView()
        updateDockFrame(animated: true)
    }

    private func wakeTemporarily() {
        onInteract()
        tempAwake = true
        applyOpacity(animated: true)
        awakeTask?.cancel()
        awakeTask = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(2500))
            guard !Task.isCancelled, let self else { return }
            self.tempAwake = false
            self.applyOpacity(animated: true)
        }
    }
}

// MARK: - SwiftUI Visual Content Inside the UIKit Draggable Container

private struct DockContentView: View {
    let device: GateDeviceProfile
    let isExpanded: Bool
    let dockedRight: Bool
    let isLifted: Bool
    let ch1Visual: GateButtonVisualState
    let ch2Visual: GateButtonVisualState
    let ch1SuccessColor: Color
    let ch2SuccessColor: Color
    let onCollapse: () -> Void
    let onExpand: () -> Void
    let onTrigger: (Int) -> Void
    let onHoldChanged: (Int, Bool) -> Void
    let onMeasuredExpandedSize: (CGSize) -> Void

    var body: some View {
        if isExpanded {
            expandedView
        } else {
            collapsedTabView
        }
    }

    private var expandedView: some View {
        VStack(spacing: 8) {
            Button(action: onCollapse) {
                VStack(spacing: 4) {
                    Capsule()
                        .fill(Color.white.opacity(0.42))
                        .frame(width: 24, height: 3.5)
                    Image(systemName: dockedRight ? "chevron.right" : "chevron.left")
                        .font(.system(size: 11, weight: .bold))
                        .foregroundStyle(.white.opacity(0.9))
                }
                .frame(width: 52, height: 30)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("收起悬浮门控")

            gateButton(ch: 1, visual: ch1Visual, successColor: ch1SuccessColor)
            gateButton(ch: 2, visual: ch2Visual, successColor: ch2SuccessColor)
        }
        .padding(.horizontal, 8)
        .padding(.top, 6)
        .padding(.bottom, 10)
        .frame(width: FloatingDockMath.expandedWidth)
        .background {
            dockBackground(shape: RoundedRectangle(cornerRadius: 28, style: .continuous))
        }
        .shadow(color: .black.opacity(isLifted ? 0.44 : 0.28), radius: isLifted ? 18 : 10, y: isLifted ? 8 : 4)
        .background {
            GeometryReader { proxy in
                Color.clear
                    .onAppear { onMeasuredExpandedSize(proxy.size) }
                    .onChange(of: proxy.size) { _, next in onMeasuredExpandedSize(next) }
            }
        }
    }

    private var collapsedTabView: some View {
        let shape = tabShape(dockedRight: dockedRight, lifted: isLifted)
        return Button(action: onExpand) {
            ZStack {
                dockBackground(shape: shape)
                    .shadow(color: .black.opacity(isLifted ? 0.40 : 0.26), radius: isLifted ? 14 : 8, y: 3)
                Image(systemName: dockedRight ? "chevron.left" : "chevron.right")
                    .font(.system(size: 13, weight: .bold))
                    .foregroundStyle(.white.opacity(0.95))
            }
            .frame(width: FloatingDockMath.tabWidth, height: FloatingDockMath.tabHeight)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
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
        }
        return UnevenRoundedRectangle(
            topLeadingRadius: 0,
            bottomLeadingRadius: 0,
            bottomTrailingRadius: 16,
            topTrailingRadius: 16,
            style: .continuous
        )
    }

    @ViewBuilder
    private func dockBackground<S: InsettableShape>(shape: S) -> some View {
        if #available(iOS 26.0, *) {
            Color.clear
                .glassEffect(Glass.regular.tint(Color.black.opacity(0.24)), in: shape)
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

    private func gateButton(ch: Int, visual: GateButtonVisualState, successColor: Color) -> some View {
        let style = device.channelStyle(ch)
        let mode = device.channelMode(ch)
        let bg: Color = {
            switch visual {
            case .success: return successColor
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

        let coreLabel = VStack(spacing: 3) {
            GateIconView(iconId: device.channelIcon(ch), channel: ch, size: 20)
                .foregroundStyle(fg)
                .frame(width: 44, height: 44)
                .background(bg, in: Circle())
                .scaleEffect(visual == .sending ? 0.94 : 1.0)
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
                    .onLongPressGesture(minimumDuration: 0.01, maximumDistance: 18, pressing: { pressing in
                        onHoldChanged(ch, pressing)
                    }, perform: {})
            } else {
                Button { onTrigger(ch) } label: { coreLabel }
                    .buttonStyle(.plain)
            }
        }
        .accessibilityLabel(device.channelLabel(ch))
    }
}
