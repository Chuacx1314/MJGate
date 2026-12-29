import MJGateCore
import SwiftUI
import UIKit

/// Optional context passed when issuing a new slot so `KeyShareSheet` can mint or bind
/// an independent MJCamProxy (:1986) `viewer` token (never embedding the Admin token).
struct CamViewerMintContext {
    let deviceId: String
    let slotId: Int
    let keyName: String
    let camLanUrl: String
    let adminToken: String
    let rebuildTokenWithViewer: (String) throws -> String
}

/// Reusable key distribution sheet (QR + Fullscreen Zoom + Copy + AirDrop + BLE 6-digit PIN + MJGR1: LAN reverse push).
struct KeyShareSheet: View {
    let title: String
    let subtitle: String
    let shareTokenString: String
    var warningNote: String?
    var camViewerContext: CamViewerMintContext?

    @Environment(\.dismiss) private var dismiss
    @Environment(\.colorScheme) private var colorScheme
    @State private var activeTokenString: String = ""
    @State private var blePeripheral = BleSharePeripheral()
    @State private var showBleSender = false
    @State private var showLanScanner = false
    @State private var isPushingLan = false
    @State private var isMintingViewer = false
    @State private var viewerTokenBound = false
    @State private var showPasteViewerAlert = false
    @State private var pasteViewerDraft = ""
    @State private var statusText: String?
    @State private var statusIsError = false
    @State private var copied = false

    private var currentToken: String {
        activeTokenString.isEmpty ? shareTokenString : activeTokenString
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 18) {
                    QRCodeImageView(content: currentToken, size: 230, allowFullscreen: true, fullscreenTitle: title)
                        .padding(.top, 4)

                    Text(subtitle)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(maxWidth: .infinity)

                    if let warningNote, !warningNote.isEmpty {
                        Label(warningNote, systemImage: "exclamationmark.triangle.fill")
                            .font(.caption)
                            .foregroundStyle(Color.mjAmberText)
                            .multilineTextAlignment(.leading)
                            .fixedSize(horizontal: false, vertical: true)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(12)
                            .adaptiveGlassCard(cornerRadius: 14, tint: .mjAmber)
                            .overlay {
                                RoundedRectangle(cornerRadius: 14, style: .continuous)
                                    .strokeBorder(Color.mjAmber.opacity(colorScheme == .dark ? 0.35 : 0.45), lineWidth: 0.75)
                            }
                    }

                    if let ctx = camViewerContext {
                        VStack(alignment: .leading, spacing: 8) {
                            Label(
                                viewerTokenBound
                                    ? "已绑定独立 viewer 监控令牌（cra=false · X-Cam-Token）"
                                    : "MJCamProxy (:1986) 独立监控令牌（推荐）",
                                systemImage: viewerTokenBound ? "checkmark.shield.fill" : "video.badge.plus"
                            )
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(viewerTokenBound ? Color.mjSageText : .primary)
                            .fixedSize(horizontal: false, vertical: true)

                            HStack(spacing: 10) {
                                Button {
                                    Task { await mintViewer(ctx: ctx) }
                                } label: {
                                    HStack(spacing: 4) {
                                        if isMintingViewer { ProgressView().controlSize(.mini) }
                                        Text("自动签发 viewer")
                                    }
                                    .frame(maxWidth: .infinity)
                                }
                                .adaptiveGlassButton()
                                .disabled(isMintingViewer || ctx.adminToken.isEmpty)

                                Button {
                                    pasteViewerDraft = ""
                                    showPasteViewerAlert = true
                                } label: {
                                    Text("粘贴令牌")
                                        .frame(maxWidth: .infinity)
                                }
                                .adaptiveGlassButton()
                            }
                        }
                        .padding(12)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .adaptiveGlassCard(cornerRadius: 16)
                    }

                    if let statusText {
                        Label(statusText, systemImage: statusIsError ? "xmark.circle.fill" : "checkmark.circle.fill")
                            .font(.caption.weight(.medium))
                            .foregroundStyle(statusIsError ? Color.mjCoralText : Color.mjSageText)
                            .multilineTextAlignment(.center)
                            .fixedSize(horizontal: false, vertical: true)
                            .frame(maxWidth: .infinity)
                    }

                    VStack(spacing: 12) {
                        PrimaryGlassButton {
                            SensitivePasteboard.copy(currentToken, expirationSeconds: 120)
                            copied = true
                            HapticsManager.shared.successDoublePulse()
                            setStatus("已复制 MJG1: 口令到本机剪贴板（2 分钟后过期）", error: false)
                        } label: {
                            Label(copied ? "已复制 MJG1: 口令" : "复制 MJG1: 口令", systemImage: copied ? "checkmark" : "doc.on.doc")
                                .frame(maxWidth: .infinity)
                        }
                        .frame(maxWidth: .infinity)

                        ShareLink(item: currentToken) {
                            Label("隔空投送 / 系统分享", systemImage: "square.and.arrow.up")
                                .frame(maxWidth: .infinity)
                        }
                        .adaptiveGlassButton()
                        .frame(maxWidth: .infinity)

                        Button {
                            showLanScanner = true
                        } label: {
                            HStack(spacing: 6) {
                                if isPushingLan { ProgressView().controlSize(.mini) }
                                Label("扫对方 MJGR1: 局域网推送", systemImage: "arrow.up.forward.circle")
                            }
                            .frame(maxWidth: .infinity)
                        }
                        .adaptiveGlassButton()
                        .disabled(isPushingLan)
                        .frame(maxWidth: .infinity)

                        if showBleSender {
                            VStack(spacing: 8) {
                                if blePeripheral.isAdvertising {
                                    Text("蓝牙 6 位配对码（请保持屏幕常亮）")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                    Text(blePeripheral.sessionPin)
                                        .font(.system(size: 34, weight: .bold, design: .monospaced))
                                        .tracking(6)
                                        .foregroundStyle(.primary)
                                }
                                Text(blePeripheral.statusText)
                                    .font(.caption)
                                    .foregroundStyle(blePeripheral.transferredSuccessfully ? Color.mjSageText : .secondary)
                                    .multilineTextAlignment(.center)
                                    .fixedSize(horizontal: false, vertical: true)
                                Button("停止蓝牙广播", role: .destructive) {
                                    stopBle()
                                }
                                .font(.footnote.weight(.semibold))
                            }
                            .padding(16)
                            .frame(maxWidth: .infinity)
                            .adaptiveGlassCard(cornerRadius: 20)
                        } else {
                            Button {
                                startBle()
                            } label: {
                                Label("开启蓝牙近场发送（6 位配对码）", systemImage: "dot.radiowaves.left.and.right")
                                    .frame(maxWidth: .infinity)
                            }
                            .adaptiveGlassButton()
                            .frame(maxWidth: .infinity)
                        }
                    }
                    .frame(maxWidth: .infinity)
                }
                .padding(.horizontal, 24)
                .padding(.vertical, 20)
                .frame(maxWidth: .infinity)
            }
            .scrollBounceBehavior(.basedOnSize)
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("完成") {
                        stopBle()
                        dismiss()
                    }
                }
            }
            .sheet(isPresented: $showLanScanner) {
                QRScannerSheetView(
                    title: "扫描接收端二维码",
                    hint: "对准对方屏幕上的 MJGR1: 二维码"
                ) { qr in
                    Task { await pushLan(qr: qr) }
                }
            }
            .alert("填写 viewer 监控令牌", isPresented: $showPasteViewerAlert) {
                SecureField("粘贴从 :1986 签发的令牌", text: $pasteViewerDraft)
                Button("应用") {
                    applyViewerToken(pasteViewerDraft)
                    pasteViewerDraft = ""
                }
                Button("取消", role: .cancel) { pasteViewerDraft = "" }
            }
            .onAppear {
                if activeTokenString.isEmpty { activeTokenString = shareTokenString }
            }
            .onDisappear {
                stopBle()
            }
        }
    }

    private func mintViewer(ctx: CamViewerMintContext) async {
        isMintingViewer = true
        defer { isMintingViewer = false }
        let targetLan = CamProxyTokenParser.replacePortWith1986(ctx.camLanUrl)
        do {
            let issued = try await CamProxyAdminClient.shared.issueToken(
                lanBaseUrl: targetLan,
                adminToken: ctx.adminToken,
                name: ctx.keyName,
                role: "viewer",
                slotHint: ctx.slotId
            )
            applyViewerToken(issued.token, minted: true)
            AppEventLog.shared.record("CAM", "随 Slot \(ctx.slotId) 签发 viewer token id=\(issued.id)")
        } catch {
            HapticsManager.shared.errorThud()
            setStatus("签发失败（需家庭内网直连 :1986）：\(error.localizedDescription)", error: true)
        }
    }

    private func applyViewerToken(_ raw: String, minted: Bool = false) {
        let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, let ctx = camViewerContext else { return }
        do {
            activeTokenString = try ctx.rebuildTokenWithViewer(clean)
            viewerTokenBound = true
            copied = false
            HapticsManager.shared.successDoublePulse()
            setStatus(minted ? "✓ 已签发并写入独立 viewer 监控令牌（二维码已更新）" : "✓ 已写入独立 viewer 监控令牌（二维码已更新）", error: false)
        } catch {
            HapticsManager.shared.errorThud()
            setStatus("重建口令失败：\(error.localizedDescription)", error: true)
        }
    }

    private func startBle() {
        showBleSender = true
        UIApplication.shared.isIdleTimerDisabled = true
        blePeripheral.start(shareToken: currentToken)
    }

    private func stopBle() {
        blePeripheral.stop()
        showBleSender = false
        UIApplication.shared.isIdleTimerDisabled = false
    }

    private func pushLan(qr: String) async {
        isPushingLan = true
        defer { isPushingLan = false }
        do {
            try await LanShareClient.pushToken(qrString: qr, shareToken: currentToken)
            HapticsManager.shared.successDoublePulse()
            setStatus("✓ 已向对方设备安全推送钥匙", error: false)
        } catch {
            HapticsManager.shared.errorThud()
            setStatus(error.localizedDescription, error: true)
        }
    }

    private func setStatus(_ msg: String, error: Bool) {
        statusText = msg
        statusIsError = error
    }
}
