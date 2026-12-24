import MJGateCore
import SwiftUI

struct DiagnosticsView: View {
    @Environment(AppModel.self) private var appModel

    @State private var probes: [ProbedLink] = []
    @State private var isProbing = false
    @State private var blePingResult: BlePingResult?
    @State private var isPingingBle = false

    var body: some View {
        Form {
            if let dev = appModel.store.activeDevice {
                Section("当前设备与固件") {
                    LabeledContent("设备名称", value: dev.displayName)
                    LabeledContent("Device ID", value: dev.deviceId)
                    LabeledContent("角色 / 槽位", value: "\(dev.role.displayName) · Slot \(dev.slotId)")
                    LabeledContent("缓存固件版本", value: appModel.deviceStatus?.fw ?? (dev.lastFwVersion.isEmpty ? "未同步" : dev.lastFwVersion))
                    if let txDbm = appModel.deviceStatus?.bleTxDbm {
                        LabeledContent("BLE 发射功率", value: "+\(txDbm) dBm")
                    }
                    LabeledContent("蓝牙状态", value: "\(appModel.router.ble.powerSummary)（权限：\(appModel.router.ble.authorizationSummary)）")
                }

                Section {
                    Button {
                        Task { await runProbes(dev) }
                    } label: {
                        HStack {
                            Label("并发探测全部链路", systemImage: "waveform.path.ecg")
                            Spacer()
                            if isProbing { ProgressView().controlSize(.small) }
                        }
                    }
                    .disabled(isProbing)

                    ForEach(probes, id: \.link) { p in
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(p.link.shortCode)
                                    .font(.headline)
                                Text(p.detail)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            Text(p.state == .ready ? "就绪 · \(p.latencyMs)ms" : (p.state == .skipped ? "跳过" : "不可达"))
                                .font(.caption.weight(.semibold))
                                .monospacedDigit()
                                .foregroundStyle(p.state == .ready ? Color.mjSage : (p.state == .skipped ? .secondary : Color.mjCoral))
                        }
                    }
                } header: {
                    Text("四层链路探测")
                } footer: {
                    Text("BLE 延迟已叠加约 \(LinkDispatchPlanner.bleHandshakeEstimateMs)ms 冷建连估算，避免与被动广播扫描耗时混淆。免费签名受限，无法读取 Wi-Fi SSID/BSSID。")
                }

                Section("BLE 加密 Ping 实测") {
                    Button {
                        Task { await runBlePing(dev) }
                    } label: {
                        HStack {
                            Label("执行一次 BLE 加密 Ping", systemImage: "dot.radiowaves.left.and.right")
                            Spacer()
                            if isPingingBle { ProgressView().controlSize(.small) }
                        }
                    }
                    .disabled(isPingingBle)

                    if let r = blePingResult {
                        LabeledContent("结果", value: r.ok ? "成功（\(r.totalMs)ms）" : "失败（\(r.stage)）")
                        if let rssi = r.rssi { LabeledContent("RSSI", value: "\(rssi) dBm") }
                        LabeledContent("MTU", value: "\(r.mtu)")
                        if let up = r.uptimeS { LabeledContent("运行时间", value: "\(up)s") }
                        if !r.error.isEmpty {
                            Text(r.error)
                                .font(.footnote)
                                .foregroundStyle(Color.mjCoral)
                        }
                    }
                }

                if !appModel.lastDiagnosticError.isEmpty {
                    Section("最近一次错误") {
                        Text(appModel.lastDiagnosticError)
                            .font(.footnote)
                            .foregroundStyle(Color.mjCoral)
                    }
                }
            } else {
                ContentUnavailableView("暂无设备", systemImage: "wrench.and.screwdriver", description: Text("请先添加或导入一台门控设备。"))
            }
        }
        .navigationTitle("硬件诊断")
        .task {
            if let dev = appModel.store.activeDevice, probes.isEmpty {
                await runProbes(dev)
            }
        }
    }

    private func runProbes(_ dev: GateDeviceProfile) async {
        isProbing = true
        defer { isProbing = false }
        probes = await appModel.router.probeAllLinks(profile: dev)
    }

    private func runBlePing(_ dev: GateDeviceProfile) async {
        isPingingBle = true
        defer { isPingingBle = false }
        blePingResult = await appModel.router.testBlePing(profile: dev)
    }
}
