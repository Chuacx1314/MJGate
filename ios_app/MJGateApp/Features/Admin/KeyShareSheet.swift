import MJGateCore
import SwiftUI
import UIKit

/// Reusable key distribution sheet (QR + Copy + AirDrop + BLE 6-digit PIN + MJGR1: LAN reverse push).
/// Fixes text clipping with explicit `.fixedSize(horizontal: false, vertical: true)` and container width.
struct KeyShareSheet: View {
    let title: String
    let subtitle: String
    let shareTokenString: String
    var warningNote: String?

    @Environment(\.dismiss) private var dismiss
    @State private var blePeripheral = BleSharePeripheral()
    @State private var showBleSender = false
    @State private var showLanScanner = false
    @State private var isPushingLan = false
    @State private var statusText: String?
    @State private var statusIsError = false
    @State private var copied = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 18) {
                    QRCodeImageView(content: shareTokenString, size: 230)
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
                            .foregroundStyle(Color.mjAmber)
                            .multilineTextAlignment(.leading)
                            .fixedSize(horizontal: false, vertical: true)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(12)
                            .adaptiveGlassCard(cornerRadius: 14, tint: .mjAmber)
                    }

                    if let statusText {
                        Label(statusText, systemImage: statusIsError ? "xmark.circle.fill" : "checkmark.circle.fill")
                            .font(.caption.weight(.medium))
                            .foregroundStyle(statusIsError ? Color.mjCoral : Color.mjSage)
                            .multilineTextAlignment(.center)
                            .fixedSize(horizontal: false, vertical: true)
                            .frame(maxWidth: .infinity)
                    }

                    VStack(spacing: 12) {
                        PrimaryGlassButton {
                            UIPasteboard.general.string = shareTokenString
                            copied = true
                            HapticsManager.shared.successDoublePulse()
                            setStatus("已复制 MJG1: 口令到剪贴板", error: false)
                        } label: {
                            Label(copied ? "已复制 MJG1: 口令" : "复制 MJG1: 口令", systemImage: copied ? "checkmark" : "doc.on.doc")
                                .frame(maxWidth: .infinity)
                        }
                        .frame(maxWidth: .infinity)

                        ShareLink(item: shareTokenString) {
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

                        if showBleSender && blePeripheral.isAdvertising {
                            VStack(spacing: 8) {
                                Text("蓝牙 6 位配对码（请保持屏幕常亮）")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                Text(blePeripheral.sessionPin)
                                    .font(.system(size: 34, weight: .bold, design: .monospaced))
                                    .tracking(6)
                                    .foregroundStyle(.primary)
                                Text(blePeripheral.statusText)
                                    .font(.caption)
                                    .foregroundStyle(blePeripheral.transferredSuccessfully ? Color.mjSage : .secondary)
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
            .onDisappear {
                stopBle()
            }
        }
    }

    private func startBle() {
        showBleSender = true
        UIApplication.shared.isIdleTimerDisabled = true
        blePeripheral.start(shareToken: shareTokenString)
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
            try await LanShareClient.pushToken(qrString: qr, shareToken: shareTokenString)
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
