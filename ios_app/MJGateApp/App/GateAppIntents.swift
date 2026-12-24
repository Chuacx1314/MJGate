import AppIntents
import Foundation

struct MJGateShortcutsProvider: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: TriggerChannel1Intent(),
            phrases: [
                "用 \(.applicationName) 开大门",
                "触发 \(.applicationName) 通道一"
            ],
            shortTitle: "触发通道 1",
            systemImageName: "door.garage.open"
        )
        AppShortcut(
            intent: TriggerChannel2Intent(),
            phrases: [
                "用 \(.applicationName) 开小门",
                "触发 \(.applicationName) 通道二"
            ],
            shortTitle: "触发通道 2",
            systemImageName: "door.left.hand.open"
        )
    }
}
