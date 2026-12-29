import SwiftUI

enum AdminSyncState: Equatable {
    case idle
    case loading(String)
    case synced(link: String, latencyMs: Int64, at: Date)
    case localSaved(String)
    case cachedError(String)
}

enum SaveButtonState: Equatable {
    case idle
    case saving
    case saved
    case retry
}

struct SyncStatusBanner: View {
    let state: AdminSyncState
    var onRetry: (() -> Void)?

    var body: some View {
        HStack(spacing: 8) {
            switch state {
            case .idle:
                Image(systemName: "arrow.down.circle")
                    .foregroundStyle(.secondary)
                Text("下拉刷新可从门控同步最新配置")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            case .loading(let msg):
                ProgressView().controlSize(.mini)
                Text(msg)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            case .synced(let link, let latencyMs, let at):
                Circle()
                    .fill(Color.mjSage)
                    .frame(width: 7, height: 7)
                Text("已同步最新 · \(link) \(latencyMs)ms · \(Self.timeString(at))")
                    .font(.caption.weight(.medium))
                    .monospacedDigit()
                    .foregroundStyle(.secondary)
            case .localSaved(let msg):
                Circle()
                    .fill(Color.mjSage)
                    .frame(width: 7, height: 7)
                Text(msg)
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.secondary)
            case .cachedError(let reason):
                Circle()
                    .fill(Color.mjAmber)
                    .frame(width: 7, height: 7)
                Text("显示本地缓存 · \(reason)")
                    .font(.caption)
                    .foregroundStyle(Color.mjAmberText)
                    .lineLimit(2)
            }
            Spacer(minLength: 4)
            if case .cachedError = state, let onRetry {
                Button("重试", action: onRetry)
                    .font(.caption.weight(.semibold))
            }
        }
        .padding(.vertical, 2)
    }

    private static let timeFormatter: DateFormatter = {
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        df.dateFormat = "HH:mm:ss"
        return df
    }()

    private static func timeString(_ date: Date) -> String {
        timeFormatter.string(from: date)
    }
}

struct SaveActionButton: View {
    let state: SaveButtonState
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 5) {
                if state == .saving {
                    ProgressView().controlSize(.mini)
                }
                Text(labelText)
                    .fontWeight(.semibold)
                    .foregroundStyle(textColor)
            }
        }
        .disabled(state == .saving)
    }

    private var labelText: String {
        switch state {
        case .idle: return "保存"
        case .saving: return "保存中"
        case .saved: return "✓ 已保存"
        case .retry: return "重试保存"
        }
    }

    private var textColor: Color {
        switch state {
        case .saved: return .mjSageText
        case .retry: return .mjAmberText
        case .saving: return .secondary
        case .idle: return .primary
        }
    }
}
