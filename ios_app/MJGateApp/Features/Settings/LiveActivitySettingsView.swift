import SwiftUI
import UIKit

struct LiveActivitySettingsView: View {
    @Environment(AppModel.self) private var appModel
    @Environment(\.openURL) private var openURL
    @State private var feedbackText: String?

    var body: some View {
        @Bindable var store = appModel.store
        let enabledBySystem = appModel.liveActivity.areActivitiesEnabled

        Form {
            Section {
                HStack {
                    Text("系统实时活动权限")
                    Spacer()
                    Text(enabledBySystem ? "已开启" : "未开启")
                        .foregroundStyle(enabledBySystem ? Color.mjSage : Color.mjCoral)
                        .fontWeight(.medium)
                }
                HStack {
                    Text("当前活跃活动数")
                    Spacer()
                    Text("\(appModel.liveActivity.activeCount)")
                        .monospacedDigit()
                        .foregroundStyle(.secondary)
                }
                if !enabledBySystem {
                    Button("前往系统设置开启") {
                        if let url = URL(string: UIApplication.openSettingsURLString) {
                            openURL(url)
                        }
                    }
                }
                if let err = appModel.liveActivity.lastError {
                    Text(err)
                        .font(.caption)
                        .foregroundStyle(Color.mjCoral)
                        .fixedSize(horizontal: false, vertical: true)
                }
            } header: {
                Text("状态")
            }

            Section {
                Toggle("启用灵动岛 / 实时活动", isOn: $store.liveActivityEnabled)
                    .tint(.mjSage)
                Toggle("倒计时自动关门", isOn: $store.liveActivityCountdown)
                    .tint(.mjSage)
                    .disabled(!store.liveActivityEnabled)
                Toggle("常开 / 自锁吸合提醒", isOn: $store.liveActivityLatchOpen)
                    .tint(.mjSage)
                    .disabled(!store.liveActivityEnabled)
                Toggle("冷却倒计时", isOn: $store.liveActivityCooldown)
                    .tint(.mjSage)
                    .disabled(!store.liveActivityEnabled)
                Toggle("点动触发短暂回执（4s）", isOn: $store.liveActivityInchingReceipt)
                    .tint(.mjSage)
                    .disabled(!store.liveActivityEnabled)
                Toggle("展开态与锁屏显示快捷按钮", isOn: $store.liveActivityShowQuickAction)
                    .tint(.mjSage)
                    .disabled(!store.liveActivityEnabled)
            } header: {
                Text("独立开关")
            } footer: {
                Text("全本地 ActivityKit 驱动（无需推送服务器或 App Group）。无灵动岛机型会在锁屏与通知中心正常显示。")
            }

            Section {
                Button {
                    appModel.liveActivity.startDemoCountdown(seconds: 15, showQuickAction: store.liveActivityShowQuickAction)
                    setFeedback("已启动 15s 倒计时演示（可回桌面或锁屏查看）")
                } label: {
                    Label("模拟倒计时（15s）", systemImage: "timer")
                }
                Button {
                    appModel.liveActivity.startDemoCountdown(seconds: 60, showQuickAction: store.liveActivityShowQuickAction)
                    setFeedback("已启动 60s 倒计时演示")
                } label: {
                    Label("模拟倒计时（60s）", systemImage: "clock.badge.checkmark")
                }
                Button {
                    appModel.liveActivity.startDemoLatch(showQuickAction: store.liveActivityShowQuickAction)
                    setFeedback("已启动常开吸合提醒演示（正计时防忘关）")
                } label: {
                    Label("模拟常开吸合提醒", systemImage: "lock.open.fill")
                }
                Button {
                    appModel.liveActivity.startDemoCooldown(seconds: 8)
                    setFeedback("已启动 8s 冷却倒计时演示")
                } label: {
                    Label("模拟冷却倒计时（8s）", systemImage: "hourglass")
                }
                Button {
                    appModel.liveActivity.startDemoInchingReceipt(showQuickAction: store.liveActivityShowQuickAction)
                    setFeedback("已启动点动回执演示（发送中 → 成功 → 4s 自动收起）")
                } label: {
                    Label("模拟点动触发回执", systemImage: "door.garage.open")
                }
                Button("一键结束全部实时活动", role: .destructive) {
                    appModel.liveActivity.endAllActivities()
                    setFeedback("已结束全部实时活动")
                }
                if let feedbackText {
                    Text(feedbackText)
                        .font(.footnote)
                        .foregroundStyle(Color.mjSage)
                        .fixedSize(horizontal: false, vertical: true)
                }
            } header: {
                Text("灵动岛测试预览")
            } footer: {
                Text("以上按钮仅在本地模拟演示，绝不会向门控发送真实指令。点击演示卡片中的「结束演示」会直接清除该条演示。")
            }
        }
        .navigationTitle("灵动岛与实时活动")
        .onAppear {
            appModel.liveActivity.refreshCount()
        }
    }

    private func setFeedback(_ msg: String) {
        HapticsManager.shared.selection()
        feedbackText = msg
    }
}
