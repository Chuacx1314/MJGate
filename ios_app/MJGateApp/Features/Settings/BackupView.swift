import MJGateCore
import SwiftUI
import UniformTypeIdentifiers

struct MjgbakDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.data, .json] }
    var content: String

    init(content: String) {
        self.content = content
    }

    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents,
              data.count <= BackupCrypto.maxFileBytes,
              let text = String(data: data, encoding: .utf8) else {
            throw MJGateCoreError.invalidFormat("备份文件无效或超过 2MB 限制")
        }
        self.content = text
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: Data(content.utf8))
    }
}

struct BackupView: View {
    @Environment(AppModel.self) private var appModel

    @State private var exportPassword = ""
    @State private var exportPasswordConfirm = ""
    @State private var isExporting = false
    @State private var exportDoc: MjgbakDocument?
    @State private var showExporter = false

    @State private var showImporter = false
    @State private var importedEnvelope = ""
    @State private var importPassword = ""
    @State private var pendingRestorePayload: BackupPayload?
    @State private var showRestoreChoice = false

    @State private var feedbackText: String?
    @State private var feedbackIsError = false

    var body: some View {
        Form {
            if let feedbackText {
                Section {
                    Label(feedbackText, systemImage: feedbackIsError ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                        .foregroundStyle(feedbackIsError ? Color.mjCoral : Color.mjSage)
                        .font(.subheadline)
                }
            }

            Section {
                SecureField("设置备份密码（至少 6 位）", text: $exportPassword)
                SecureField("再次确认密码", text: $exportPasswordConfirm)
                Button {
                    Task { await prepareExport() }
                } label: {
                    HStack {
                        Label("导出加密备份（.mjgbak）", systemImage: "square.and.arrow.up")
                        Spacer()
                        if isExporting { ProgressView().controlSize(.small) }
                    }
                }
                .disabled(isExporting || appModel.store.devices.isEmpty)
            } header: {
                Text("导出备份")
            } footer: {
                Text("与 Android v2.3.14+ .mjgbak v2 逐字节互通（含设备、钥匙及本机 Admin cam_token / 快捷口令等加密 localSecrets，PBKDF2-HMAC-SHA256 12 万次 + AES-256-GCM）。免费签名重签请勿卸载旧包。")
            }

            Section {
                Button {
                    showImporter = true
                } label: {
                    Label("选择 .mjgbak 备份文件", systemImage: "square.and.arrow.down")
                }

                if !importedEnvelope.isEmpty {
                    SecureField("输入备份密码", text: $importPassword)
                    Button("解密并预览设备") {
                        Task { await decryptImported() }
                    }
                    .disabled(importPassword.isEmpty)
                }
            } header: {
                Text("从备份恢复")
            } footer: {
                Text("导入文件上限 2MB；密码仅用于本地解密，绝不会被保存。")
            }
        }
        .navigationTitle("加密备份与恢复")
        .fileExporter(
            isPresented: $showExporter,
            document: exportDoc,
            contentType: .data,
            defaultFilename: defaultBackupFilename()
        ) { result in
            switch result {
            case .success:
                exportPassword = ""
                exportPasswordConfirm = ""
                setFeedback("✓ 加密备份已保存", error: false)
            case .failure(let err):
                setFeedback("导出失败：\(err.localizedDescription)", error: true)
            }
        }
        .fileImporter(
            isPresented: $showImporter,
            allowedContentTypes: [.data, .json],
            allowsMultipleSelection: false
        ) { result in
            handlePickedFile(result)
        }
        .confirmationDialog(
            restoreDialogTitle,
            isPresented: $showRestoreChoice,
            titleVisibility: .visible
        ) {
            if let payload = pendingRestorePayload {
                Button("合并导入（保留现有设备）") {
                    appModel.store.restoreBackup(payload, replaceAll: false)
                    cleanupImportState()
                    setFeedback("✓ 已合并恢复 \(payload.devices.count) 台设备", error: false)
                }
                Button("覆盖还原（替换本机全部设备）", role: .destructive) {
                    appModel.store.restoreBackup(payload, replaceAll: true)
                    cleanupImportState()
                    setFeedback("✓ 已覆盖还原 \(payload.devices.count) 台设备", error: false)
                }
            }
            Button("取消", role: .cancel) {
                pendingRestorePayload = nil
            }
        } message: {
            Text(restorePreviewMessage)
        }
    }

    private var restoreDialogTitle: String {
        guard let p = pendingRestorePayload else { return "确认恢复" }
        return "已解密 \(p.devices.count) 台设备"
    }

    private var restorePreviewMessage: String {
        guard let p = pendingRestorePayload else { return "" }
        let preview = p.devices.prefix(5).map { "• \($0.displayName)（槽位 \($0.slotId) · \($0.role.displayName)）" }
        let extra = p.devices.count > 5 ? "\n…等共 \(p.devices.count) 台设备" : ""
        let secNote: String
        if let sec = p.localSecrets {
            secNote = sec.nonEmptyCount > 0 ? "\n\n附加密钥：\(sec.summaryText)" : "\n\n附加密钥：无"
        } else {
            secNote = "\n\n提示：旧版 v1 备份不含附加密钥，还原时将保留本机现有附加密钥。"
        }
        return preview.joined(separator: "\n") + extra + secNote
    }

    private func prepareExport() async {
        guard exportPassword.count >= BackupCrypto.minPasswordLength else {
            setFeedback("备份密码至少 \(BackupCrypto.minPasswordLength) 位", error: true)
            return
        }
        guard exportPassword == exportPasswordConfirm else {
            setFeedback("两次输入的密码不一致", error: true)
            return
        }
        isExporting = true
        defer { isExporting = false }
        let pw = exportPassword
        do {
            let plain = try appModel.store.exportBackupPlaintext()
            let encrypted = try await Task.detached(priority: .userInitiated) {
                try BackupCrypto.encryptBackup(plaintextJson: plain, password: pw)
            }.value
            exportDoc = MjgbakDocument(content: encrypted)
            showExporter = true
        } catch {
            setFeedback(error.localizedDescription, error: true)
        }
    }

    private func handlePickedFile(_ result: Result<[URL], Error>) {
        switch result {
        case .success(let urls):
            guard let url = urls.first else { return }
            let access = url.startAccessingSecurityScopedResource()
            defer { if access { url.stopAccessingSecurityScopedResource() } }
            do {
                if let fileSize = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize,
                   fileSize > BackupCrypto.maxFileBytes {
                    setFeedback("备份文件超过 2MB 限制", error: true)
                    return
                }
                let data = try Data(contentsOf: url)
                guard data.count <= BackupCrypto.maxFileBytes else {
                    setFeedback("备份文件超过 2MB 限制", error: true)
                    return
                }
                guard let text = String(data: data, encoding: .utf8) else {
                    setFeedback("备份文件编码无效", error: true)
                    return
                }
                importedEnvelope = text
                setFeedback("已读取备份文件，请输入密码解密", error: false)
            } catch {
                setFeedback("读取文件失败：\(error.localizedDescription)", error: true)
            }
        case .failure(let err):
            setFeedback("未选择文件：\(err.localizedDescription)", error: true)
        }
    }

    private func decryptImported() async {
        let env = importedEnvelope
        let pw = importPassword
        do {
            let payload = try await Task.detached(priority: .userInitiated) {
                let plain = try BackupCrypto.decryptBackup(envelopeJson: env, password: pw)
                return try BackupPayload.decodePlaintextJson(plain)
            }.value
            pendingRestorePayload = payload
            showRestoreChoice = true
        } catch {
            setFeedback(error.localizedDescription, error: true)
        }
    }

    private func cleanupImportState() {
        importedEnvelope = ""
        importPassword = ""
        pendingRestorePayload = nil
    }

    private func defaultBackupFilename() -> String {
        let df = DateFormatter()
        df.dateFormat = "yyyyMMdd-HHmm"
        return "MJGate-\(df.string(from: Date())).mjgbak"
    }

    private func setFeedback(_ text: String, error: Bool) {
        feedbackText = text
        feedbackIsError = error
    }
}
