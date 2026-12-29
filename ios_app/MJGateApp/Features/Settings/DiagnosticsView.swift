import MJGateCore
import SwiftUI

struct DiagnosticsView: View {
    @Environment(AppModel.self) private var appModel

    @State private var probes: [ProbedLink] = []
    @State private var isProbing = false
    @State private var blePingResult: BlePingResult?
    @State private var isPingingBle = false
    @State private var isPingingLan = false
    @State private var lanPingMsg: String?
    @State private var lanPingOk = false
    @State private var isPingingRemote = false
    @State private var remotePingMsg: String?
    @State private var remotePingOk = false
    @State private var showEventLog = false
    @State private var eventEntries: [AppEventLog.Entry] = []
    @State private var copiedEventLog = false

    var body: some View {
        Form {
            if let dev = appModel.store.activeDevice {
                Section("当前设备与配置摘要") {
                    LabeledContent("设备名称", value: dev.displayName)
                    LabeledContent("Device ID", value: dev.deviceId)
                    LabeledContent("角色 / 槽位", value: "\(dev.role.displayName) · Slot \(dev.slotId)")
                    LabeledContent("缓存固件版本", value: appModel.deviceStatus?.fw ?? (dev.lastFwVersion.isEmpty ? "未同步" : dev.lastFwVersion))
                    LabeledContent("当前网络", value: appModel.router.networkSummary)
                    let geoCheck = appModel.router.location.evaluateZone(for: dev)
                    LabeledContent("GPS 围栏", value: "\(geoCheck.zone.rawValue.uppercased()) · \(geoCheck.note)")
                    LabeledContent("静态 IP", value: dev.staticIp.isEmpty ? "未设置" : dev.staticIp)
                    LabeledContent("mDNS 主机", value: dev.mdnsHost.isEmpty ? "mjgate.local" : dev.mdnsHost)
                    LabeledContent("远程通道", value: dev.hasRemoteConfig ? HttpTransport.extractHostDisplay(dev.remoteUrl) : "未配置")
                    LabeledContent("远程鉴权密钥", value: dev.remoteHeaderValue.isEmpty ? "未配置" : "已配置")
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

                Section("单链路加密 Ping 实测") {
                    Button {
                        Task { await runSinglePing(dev, mode: .lan) }
                    } label: {
                        HStack {
                            Label("执行 LAN 加密 Ping", systemImage: "wifi")
                            Spacer()
                            if isPingingLan { ProgressView().controlSize(.small) }
                        }
                    }
                    .disabled(isPingingLan)
                    if let msg = lanPingMsg {
                        Text(msg)
                            .font(.footnote)
                            .foregroundStyle(lanPingOk ? Color.mjSage : Color.mjCoral)
                            .fixedSize(horizontal: false, vertical: true)
                    }

                    Button {
                        Task { await runSinglePing(dev, mode: .remote) }
                    } label: {
                        HStack {
                            Label("执行远程 HTTPS 加密 Ping", systemImage: "globe")
                            Spacer()
                            if isPingingRemote { ProgressView().controlSize(.small) }
                        }
                    }
                    .disabled(isPingingRemote)
                    if let msg = remotePingMsg {
                        Text(msg)
                            .font(.footnote)
                            .foregroundStyle(remotePingOk ? Color.mjSage : Color.mjCoral)
                            .fixedSize(horizontal: false, vertical: true)
                    }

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

                Section {
                    DisclosureGroup("运行日志（已脱敏 · \(eventEntries.count) 条）", isExpanded: $showEventLog) {
                        HStack(spacing: 12) {
                            Button {
                                UIPasteboard.general.string = AppEventLog.shared.formattedText()
                                copiedEventLog = true
                                HapticsManager.shared.successDoublePulse()
                            } label: {
                                Label(copiedEventLog ? "已复制" : "复制日志", systemImage: copiedEventLog ? "checkmark" : "doc.on.doc")
                                    .font(.caption.weight(.semibold))
                            }
                            .buttonStyle(.borderless)
                            Button(role: .destructive) {
                                AppEventLog.shared.clear()
                                eventEntries = []
                                copiedEventLog = false
                            } label: {
                                Label("清空", systemImage: "trash")
                                    .font(.caption.weight(.semibold))
                            }
                            .buttonStyle(.borderless)
                            Spacer()
                            Button("刷新") {
                                eventEntries = AppEventLog.shared.snapshot()
                            }
                            .font(.caption.weight(.semibold))
                            .buttonStyle(.borderless)
                        }
                        if eventEntries.isEmpty {
                            Text("暂无运行记录")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        } else {
                            ForEach(eventEntries.prefix(40)) { e in
                                Text("[\(Self.logTimeFormatter.string(from: e.timestamp))] [\(e.tag)] \(e.message)")
                                    .font(.system(.caption2, design: .monospaced))
                                    .foregroundStyle(.secondary)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                        }
                    }
                }
            } else {
                ContentUnavailableView("暂无设备", systemImage: "wrench.and.screwdriver", description: Text("请先添加或导入一台门控设备。"))
            }
        }
        .navigationTitle("硬件诊断")
        .task {
            eventEntries = AppEventLog.shared.snapshot()
            if let dev = appModel.store.activeDevice, probes.isEmpty {
                await runProbes(dev)
            }
        }
    }

    private static let logTimeFormatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "HH:mm:ss"
        return f
    }()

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

    private func runSinglePing(_ dev: GateDeviceProfile, mode: TransportMode) async {
        if mode == .lan { isPingingLan = true } else { isPingingRemote = true }
        defer {
            if mode == .lan { isPingingLan = false } else { isPingingRemote = false }
        }
        do {
            let res = try await appModel.router.executeCommand(profile: dev, cmd: "ping", allowSoftAp: false, modeOverride: mode)
            let up = (res.json["uptime_s"] as? NSNumber)?.int64Value ?? 0
            let msg = "✓ 成功 · \(res.endpoint) · \(res.latencyMs)ms · uptime \(up)s"
            if mode == .lan { lanPingOk = true; lanPingMsg = msg } else { remotePingOk = true; remotePingMsg = msg }
        } catch let apiErr as GateApiError {
            let msg = "失败 [\(apiErr.code)] \(apiErr.detail)"
            if mode == .lan { lanPingOk = false; lanPingMsg = msg } else { remotePingOk = false; remotePingMsg = msg }
        } catch {
            let ns = error as NSError
            let msg = "失败 [\(ns.code)] \(error.localizedDescription)"
            if mode == .lan { lanPingOk = false; lanPingMsg = msg } else { remotePingOk = false; remotePingMsg = msg }
        }
    }
}
