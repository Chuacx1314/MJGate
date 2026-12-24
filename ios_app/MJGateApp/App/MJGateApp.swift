import SwiftUI

@main
struct MJGateApp: App {
    @State private var appModel = AppModel()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            Group {
                if appModel.isUnlocked {
                    HomeView()
                } else {
                    lockScreen
                }
            }
            .environment(appModel)
            .preferredColorScheme(appModel.preferredColorScheme)
            .onOpenURL { url in
                appModel.handleIncomingURL(url)
            }
            .onReceive(NotificationCenter.default.publisher(for: PendingIntentBus.triggerNotification)) { _ in
                appModel.drainPendingIntent()
            }
            .onReceive(NotificationCenter.default.publisher(for: PendingActivityActionBus.actionNotification)) { _ in
                appModel.drainPendingActivityAction()
            }
            .onChange(of: scenePhase) { _, newPhase in
                appModel.handleScenePhase(newPhase)
            }
        }
    }

    private var lockScreen: some View {
        ZStack {
            AmbientCanvasBackground()
            VStack(spacing: 20) {
                Image(systemName: "lock.shield.fill")
                    .font(.system(size: 52, weight: .semibold))
                    .foregroundStyle(.primary)
                Text("MJGate 已锁定")
                    .font(.title2.weight(.semibold))
                PrimaryGlassButton {
                    Task { await appModel.authenticateFaceId() }
                } label: {
                    Label("使用面容 / 密码解锁", systemImage: "faceid")
                }
            }
            .padding(32)
            .adaptiveGlassCard(cornerRadius: 28)
            .padding()
        }
    }
}
