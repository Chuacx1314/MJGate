import MJGateCore
import SwiftUI
import UIKit

struct AppUpdateView: View {
    @Environment(AppModel.self) private var appModel
    @Environment(\.openURL) private var openURL

    private let updater = AppUpdateService()
    @State private var isChecking = false
    @State private var latestInfo: AppReleaseInfo?
    @State private var feedbackText: String?
    @State private var feedbackIsError = false

    private var currentVersion: String {
        Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "1.0.0"
    }

    var body: some View {
        @Bindable var store = appModel.store
        Form {
            Section("当前版本") {
                LabeledContent("MJGate iOS", value: "v\(currentVersion)")
            }

            Section {
                TextField("默认 GitHub 仓库（留空使用官方源）", text: $store.updateUrl)
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                Toggle("同源时携带门控远程鉴权头", isOn: $store.updateUseRemoteAuth)
                    .tint(.mjSage)

                Button {
                    Task { await check() }
                } label: {
                    HStack {
                        Label("检查更新", systemImage: "arrow.triangle.2.circlepath")
                        Spacer()
                        if isChecking { ProgressView().controlSize(.small) }
                    }
                }
                .disabled(isChecking)
            } header: {
                Text("更新源")
            } footer: {
                Text("严格执行同源校验：永远不会将 X-Gate-Key 或 CF-Access Token 发送至 GitHub 或不同域名的服务器。")
            }

            if let feedbackText {
                Section {
                    Label(feedbackText, systemImage: feedbackIsError ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                        .font(.footnote)
                        .foregroundStyle(feedbackIsError ? Color.mjCoral : Color.mjSage)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }

            if let info = latestInfo {
                let hasNewer = AppUpdateParser.isNewerThan(info, currentVersion: currentVersion)
                Section(hasNewer ? "发现新版本 v\(info.versionName)" : "已是最新版本（v\(info.versionName)）") {
                    LabeledContent("来源", value: info.sourceKind)
                    if let sha = info.sha256 {
                        HStack {
                            Text("SHA-256")
                            Spacer()
                            Button("复制校验值") {
                                UIPasteboard.general.string = sha
                                HapticsManager.shared.successDoublePulse()
                                setFeedback("已复制 .ipa SHA-256", error: false)
                            }
                            .font(.caption.weight(.semibold))
                        }
                    }
                    if !info.changelog.isEmpty {
                        Text(info.changelog)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    if let url = URL(string: info.downloadUrl),
                       let scheme = url.scheme?.lowercased(),
                       scheme == "https" || scheme == "http" {
                        PrimaryGlassButton {
                            openURL(url)
                        } label: {
                            Label("前往下载 .ipa", systemImage: "arrow.down.circle")
                                .frame(maxWidth: .infinity)
                        }
                        .frame(maxWidth: .infinity)
                    }
                }
            }

            Section("侧载更新提醒") {
                Text("免费个人签名无法自安装 .ipa。下载后请通过 AltStore / SideStore / Sideloadly 使用同一 Apple ID 直接覆盖重签，切勿卸载旧包，以保留钥匙串和防重放计数器。")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .navigationTitle("检查更新")
    }

    private func check() async {
        isChecking = true
        defer { isChecking = false }
        feedbackText = nil
        do {
            let info = try await updater.checkLatest(
                rawSourceUrl: appModel.store.updateUrl,
                useRemoteAuth: appModel.store.updateUseRemoteAuth,
                activeProfile: appModel.store.activeDevice
            )
            latestInfo = info
            if AppUpdateParser.isNewerThan(info, currentVersion: currentVersion) {
                HapticsManager.shared.successDoublePulse()
                setFeedback("发现新版本 v\(info.versionName)", error: false)
            } else {
                setFeedback("当前已是最新版本", error: false)
            }
        } catch is CancellationError {
        } catch {
            HapticsManager.shared.errorThud()
            setFeedback(error.localizedDescription, error: true)
        }
    }

    private func setFeedback(_ msg: String, error: Bool) {
        feedbackText = msg
        feedbackIsError = error
    }
}
