import AVFoundation
import CoreImage.CIFilterBuiltins
import SwiftUI

// MARK: - High-contrast QR Generator

struct QRCodeImageView: View {
    let content: String
    var size: CGFloat = 220
    var allowFullscreen: Bool = true
    var fullscreenTitle: String = "扫描二维码"

    @State private var showFullscreen = false
    @State private var cachedQR: UIImage?
    private static let sharedCIContext = CIContext()

    var body: some View {
        VStack(spacing: 8) {
            Group {
                if let uiImage = cachedQR {
                    Image(uiImage: uiImage)
                        .interpolation(.none)
                        .resizable()
                        .scaledToFit()
                } else {
                    Image(systemName: "qrcode")
                        .font(.system(size: 48))
                        .foregroundStyle(.secondary)
                }
            }
            .frame(width: size, height: size)
            .padding(16)
            .background(Color.white, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
            .shadow(color: .black.opacity(0.14), radius: 12, x: 0, y: 6)
            .onTapGesture {
                if allowFullscreen && cachedQR != nil {
                    HapticsManager.shared.selection()
                    showFullscreen = true
                }
            }

            if allowFullscreen && cachedQR != nil {
                Text(content.count > 700 ? "内容较长，点击放大高亮或改用蓝牙 / MJGR1: 直传" : "点击二维码可全屏高亮放大（20–30cm 扫码）")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }
        }
        .task(id: content) {
            cachedQR = Self.makeQR(from: content, scale: 8)
        }
        .fullScreenCover(isPresented: $showFullscreen) {
            QRFullscreenModalView(title: fullscreenTitle, content: content)
        }
    }

    fileprivate static func makeQR(from string: String, scale: CGFloat) -> UIImage? {
        guard !string.isEmpty, let data = string.data(using: .utf8) else { return nil }
        let filter = CIFilter.qrCodeGenerator()
        filter.message = data
        filter.correctionLevel = string.count > 700 ? "L" : "M"
        guard let output = filter.outputImage else { return nil }
        let scaled = output.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
        guard let cg = sharedCIContext.createCGImage(scaled, from: scaled.extent) else { return nil }
        return UIImage(cgImage: cg)
    }
}

private struct QRFullscreenModalView: View {
    let title: String
    let content: String
    @Environment(\.dismiss) private var dismiss
    @State private var prevBrightness: CGFloat?

    var body: some View {
        ZStack {
            Color.white.ignoresSafeArea()
            VStack(spacing: 24) {
                Text(title)
                    .font(.headline.weight(.semibold))
                    .foregroundStyle(Color.mjCharcoal)

                if let uiImage = QRCodeImageView.makeQR(from: content, scale: 14) {
                    Image(uiImage: uiImage)
                        .interpolation(.none)
                        .resizable()
                        .scaledToFit()
                        .padding(20)
                        .frame(maxWidth: 420, maxHeight: 420)
                }

                Text("请保持屏幕 20–30cm 对准扫码框 · 轻点关闭")
                    .font(.caption)
                    .foregroundStyle(.gray)
            }
            .padding(24)
        }
        .contentShape(Rectangle())
        .onTapGesture { dismiss() }
        .onAppear {
            if let screen = Self.activeScreen() {
                prevBrightness = screen.brightness
                screen.brightness = max(screen.brightness, 0.92)
            }
        }
        .onDisappear {
            if let prev = prevBrightness, let screen = Self.activeScreen() {
                screen.brightness = prev
            }
        }
    }

    private static func activeScreen() -> UIScreen? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        return (scenes.first { $0.activationState == .foregroundActive } ?? scenes.first)?.screen
    }
}

// MARK: - AspectFill Native Camera QR Scanner

struct QRScannerSheetView: View {
    let title: String
    let hint: String
    let onCode: (String) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var cameraError: String?

    var body: some View {
        NavigationStack {
            ZStack {
                Color.black.ignoresSafeArea()
                if let cameraError {
                    ContentUnavailableView {
                        Label("无法开启相机", systemImage: "camera.fill")
                    } description: {
                        Text(cameraError)
                    }
                } else {
                    CameraPreviewRepresentable(
                        onCodeDetected: { code in
                            onCode(code)
                            dismiss()
                        },
                        onError: { err in
                            cameraError = err
                        }
                    )
                    .ignoresSafeArea()

                    RoundedRectangle(cornerRadius: 24, style: .continuous)
                        .strokeBorder(Color.white.opacity(0.85), lineWidth: 2)
                        .frame(width: 240, height: 240)
                        .shadow(color: .black.opacity(0.5), radius: 12)

                    VStack {
                        Spacer()
                        Text(hint)
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(.white)
                            .padding(.horizontal, 16)
                            .padding(.vertical, 10)
                            .background(Color.black.opacity(0.68), in: Capsule())
                            .padding(.bottom, 40)
                    }
                }
            }
            .environment(\.colorScheme, .dark)
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { dismiss() }
                }
            }
        }
    }
}

private struct CameraPreviewRepresentable: UIViewControllerRepresentable {
    let onCodeDetected: (String) -> Void
    let onError: (String) -> Void

    func makeUIViewController(context: Context) -> QRScannerViewController {
        let vc = QRScannerViewController()
        vc.onCodeDetected = onCodeDetected
        vc.onError = onError
        return vc
    }

    func updateUIViewController(_ uiViewController: QRScannerViewController, context: Context) {}
}

private final class QRScannerViewController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onCodeDetected: ((String) -> Void)?
    var onError: ((String) -> Void)?

    private let session = AVCaptureSession()
    private var previewLayer: AVCaptureVideoPreviewLayer?
    private var delivered = false
    private let sessionQueue = DispatchQueue(label: "com.mjgate.qrscanner")
    private var disappeared = false

    deinit {
        session.stopRunning()
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        checkPermissionAndConfigure()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        previewLayer?.frame = view.bounds
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        disappeared = true
        sessionQueue.async { [weak self] in
            self?.session.stopRunning()
        }
    }

    private func checkPermissionAndConfigure() {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            configureSession()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
                DispatchQueue.main.async {
                    guard let self, !self.disappeared, self.isViewLoaded, self.view.window != nil, !self.isBeingDismissed else {
                        return
                    }
                    if granted {
                        self.configureSession()
                    } else {
                        self.onError?("请在系统设置中允许 MJGate 使用相机扫描二维码。")
                    }
                }
            }
        default:
            onError?("相机权限已被拒绝，请在系统设置中开启。")
        }
    }

    private func configureSession() {
        guard let device = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: device),
              session.canAddInput(input) else {
            onError?("当前设备未检测到可用摄像头。")
            return
        }
        session.addInput(input)

        let metadataOutput = AVCaptureMetadataOutput()
        guard session.canAddOutput(metadataOutput) else {
            onError?("无法初始化二维码识别器。")
            return
        }
        session.addOutput(metadataOutput)
        metadataOutput.setMetadataObjectsDelegate(self, queue: .main)
        metadataOutput.metadataObjectTypes = [.qr]

        let layer = AVCaptureVideoPreviewLayer(session: session)
        layer.videoGravity = .resizeAspectFill
        layer.frame = view.bounds
        view.layer.addSublayer(layer)
        previewLayer = layer

        sessionQueue.async { [weak self] in
            self?.session.startRunning()
        }
    }

    func metadataOutput(
        _ output: AVCaptureMetadataOutput,
        didOutput metadataObjects: [AVMetadataObject],
        from connection: AVCaptureConnection
    ) {
        guard !delivered,
              let obj = metadataObjects.first as? AVMetadataMachineReadableCodeObject,
              let str = obj.stringValue,
              !str.isEmpty else {
            return
        }
        delivered = true
        sessionQueue.async { [weak self] in
            self?.session.stopRunning()
        }
        UINotificationFeedbackGenerator().notificationOccurred(.success)
        onCodeDetected?(str)
    }
}
