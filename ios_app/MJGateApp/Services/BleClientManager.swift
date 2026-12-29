import CoreBluetooth
import Foundation
import MJGateCore

struct BleProbeOutcome: Sendable {
    let found: Bool
    let scanMs: Int64
    let rssi: Int?
    let statusFlags: UInt8?
    let detail: String
}

struct BleExchangeOutcome: Sendable {
    let responseBytes: Data
    let rssi: Int?
    let mtu: Int
    let statusFlags: UInt8?
    let totalMs: Int64
}

/// CoreBluetooth GATT client for ESP32 MJGate:
/// - Strictly matches Service UUID `7b9a0001-...` + Manufacturer Data (0xFFFF + 6B MAC)
///   or `INFO_CHALLENGE[2..7]`, never name prefix.
/// - Subscribes to `CMD_RX` Notify BEFORE sending `CMD_TX`.
/// - Always disconnects immediately after each transaction or entering background
///   so ESP32's single BLE slot is never hogged.
final class BleClientManager: NSObject, @unchecked Sendable {
    private let serviceUUID = CBUUID(string: GateBleConstants.serviceUUIDString)
    private let infoUUID = CBUUID(string: GateBleConstants.infoChallengeUUIDString)
    private let txUUID = CBUUID(string: GateBleConstants.cmdTxUUIDString)
    private let rxUUID = CBUUID(string: GateBleConstants.cmdRxUUIDString)

    private let queue = DispatchQueue(label: "com.mjgate.ble.client")
    private var central: CBCentralManager!
    private let stateLock = NSLock()

    // Cached state for diagnostics (protected by stateLock)
    private var _lastRssi: Int?
    private var _lastMtu: Int = 23
    private var _lastStatusFlags: UInt8?

    var lastRssi: Int? {
        stateLock.lock(); defer { stateLock.unlock() }; return _lastRssi
    }
    var lastMtu: Int {
        stateLock.lock(); defer { stateLock.unlock() }; return _lastMtu
    }
    var lastStatusFlags: UInt8? {
        stateLock.lock(); defer { stateLock.unlock() }; return _lastStatusFlags
    }
    private func setDiag(rssi: Int? = nil, mtu: Int? = nil, flags: UInt8? = nil) {
        stateLock.lock()
        if let rssi { _lastRssi = rssi }
        if let mtu { _lastMtu = mtu }
        if let flags { _lastStatusFlags = flags }
        stateLock.unlock()
    }

    // Power-on waiters
    private var powerWaiters: [CheckedContinuation<CBManagerState, Never>] = []
    private var powerTimer: DispatchWorkItem?

    // Active probe
    private var probeTargetId: String?
    private var probeStartedAtMs: Int64 = 0
    private var probeDone: ((BleProbeOutcome) -> Void)?
    private var discoveredPeripherals: [String: (peripheral: CBPeripheral, rssi: Int, flags: UInt8?, seenAtMs: Int64)] = [:]

    // Active GATT transaction
    private var txPeripheral: CBPeripheral?
    private var txTargetId: String?
    private var txPairMode = false
    private var txInfoChar: CBCharacteristic?
    private var txWriteChar: CBCharacteristic?
    private var txNotifyChar: CBCharacteristic?
    private var txBuildFrame: ((Data) throws -> Data)?
    private var txOnBeforeSend: (() -> Void)?
    private var txPendingChunks: [Data] = []
    private var txChunkIndex = 0
    private var txReassembler = BleChunker.Reassembler()
    private var txStartedAtMs: Int64 = 0
    private var txCompletion: ((Result<BleExchangeOutcome, Error>) -> Void)?
    private var txTimer: DispatchWorkItem?
    private var probeTimer: DispatchWorkItem?

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: queue, options: [CBCentralManagerOptionShowPowerAlertKey: false])
    }

    var managerState: CBManagerState {
        central.state
    }

    var authorizationSummary: String {
        switch CBCentralManager.authorization {
        case .allowedAlways: return "已授权"
        case .denied: return "已拒绝"
        case .restricted: return "受限制"
        case .notDetermined: return "未请求"
        @unknown default: return "未知"
        }
    }

    var powerSummary: String {
        switch central.state {
        case .poweredOn: return "已开启"
        case .poweredOff: return "未开启"
        case .unauthorized: return "未授权"
        case .unsupported: return "不支持 BLE"
        case .resetting: return "重置中"
        case .unknown: return "初始化中"
        @unknown default: return "未知"
        }
    }

    func disconnectImmediately() {
        queue.async { [weak self] in
            self?.abortActiveTransaction(error: GateApiError(code: "ERR_BLE_CANCELLED", detail: "已断开蓝牙连接"))
            self?.central.stopScan()
        }
    }

    func probeDevice(deviceId: String, timeoutMs: Int = 1600) async -> BleProbeOutcome {
        let readyState = await waitForPoweredOn(timeoutMs: 900)
        guard readyState == .poweredOn else {
            return BleProbeOutcome(found: false, scanMs: 0, rssi: nil, statusFlags: nil, detail: powerSummary)
        }
        let targetUpper = deviceId.uppercased()
        return await withCheckedContinuation { cont in
            queue.async { [weak self] in
                guard let self else {
                    cont.resume(returning: BleProbeOutcome(found: false, scanMs: 0, rssi: nil, statusFlags: nil, detail: "已释放"))
                    return
                }
                if self.txPeripheral != nil {
                    cont.resume(returning: BleProbeOutcome(found: false, scanMs: 0, rssi: nil, statusFlags: nil, detail: "蓝牙忙碌"))
                    return
                }
                self.probeTimer?.cancel()
                if let prevProbe = self.probeDone {
                    self.probeDone = nil
                    self.probeTargetId = nil
                    prevProbe(BleProbeOutcome(found: false, scanMs: 0, rssi: nil, statusFlags: nil, detail: "被新探测取代"))
                }
                self.probeTargetId = targetUpper
                self.probeStartedAtMs = Self.nowMs()
                self.probeDone = { [weak self] outcome in
                    self?.probeTimer?.cancel()
                    self?.probeTimer = nil
                    self?.probeDone = nil
                    self?.probeTargetId = nil
                    if self?.txPeripheral == nil {
                        self?.central.stopScan()
                    }
                    cont.resume(returning: outcome)
                }
                self.central.scanForPeripherals(withServices: [self.serviceUUID], options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
                let timer = DispatchWorkItem { [weak self] in
                    guard let self, let cb = self.probeDone else { return }
                    let dt = Self.nowMs() - self.probeStartedAtMs
                    cb(BleProbeOutcome(found: false, scanMs: dt, rssi: nil, statusFlags: nil, detail: "未扫描到广播"))
                }
                self.probeTimer = timer
                self.queue.asyncAfter(deadline: .now() + .milliseconds(timeoutMs), execute: timer)
            }
        }
    }

    func exchangeEncrypted(
        targetDeviceId: String?,
        timeoutMs: Int = 10_000,
        onBeforeSend: (() -> Void)? = nil,
        buildFrame: @escaping (Data) throws -> Data
    ) async throws -> BleExchangeOutcome {
        let readyState = await waitForPoweredOn(timeoutMs: 1500)
        guard readyState == .poweredOn else {
            throw GateApiError(code: "ERR_BLE_OFF", detail: "蓝牙状态：\(powerSummary)")
        }
        return try await withCheckedThrowingContinuation { cont in
            queue.async { [weak self] in
                guard let self else {
                    cont.resume(throwing: GateApiError(code: "ERR_BLE_INTERNAL", detail: "BLE 控制器已释放"))
                    return
                }
                self.abortActiveTransaction(error: GateApiError(code: "ERR_BLE_CANCELLED", detail: "被新任务取代"))
                self.probeTimer?.cancel()
                if let pendingProbe = self.probeDone {
                    self.probeDone = nil
                    self.probeTargetId = nil
                    pendingProbe(BleProbeOutcome(found: false, scanMs: 0, rssi: nil, statusFlags: nil, detail: "让位给连接任务"))
                }

                let targetUpper = targetDeviceId?.uppercased()
                self.txTargetId = targetUpper
                self.txPairMode = (targetUpper == nil)
                self.txBuildFrame = buildFrame
                self.txOnBeforeSend = onBeforeSend
                self.txInfoChar = nil
                self.txWriteChar = nil
                self.txNotifyChar = nil
                self.txPendingChunks = []
                self.txChunkIndex = 0
                self.txReassembler.reset()
                self.txStartedAtMs = Self.nowMs()
                self.txCompletion = { [weak self] result in
                    if let self {
                        self.txTimer?.cancel()
                        self.txTimer = nil
                        let p = self.txPeripheral
                        self.txPeripheral = nil
                        self.txCompletion = nil
                        self.txBuildFrame = nil
                        self.txOnBeforeSend = nil
                        self.txInfoChar = nil
                        self.txWriteChar = nil
                        self.txNotifyChar = nil
                        self.txPendingChunks = []
                        self.central.stopScan()
                        if let p {
                            self.central.cancelPeripheralConnection(p)
                        }
                    }
                    cont.resume(with: result)
                }

                let timer = DispatchWorkItem { [weak self] in
                    self?.finishTx(with: .failure(GateApiError(code: "ERR_BLE_TIMEOUT", detail: "蓝牙通信超时")))
                }
                self.txTimer = timer
                self.queue.asyncAfter(deadline: .now() + .milliseconds(timeoutMs), execute: timer)

                // Reuse recently discovered peripheral handle to avoid an extra scan delay.
                if let targetUpper,
                   let cached = self.discoveredPeripherals[targetUpper],
                   (Self.nowMs() - cached.seenAtMs) <= 15_000 {
                    self.setDiag(rssi: cached.rssi, flags: cached.flags)
                    self.connect(to: cached.peripheral)
                } else {
                    self.central.scanForPeripherals(withServices: [self.serviceUUID], options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
                }
            }
        }
    }

    private func waitForPoweredOn(timeoutMs: Int) async -> CBManagerState {
        await withCheckedContinuation { cont in
            queue.async { [weak self] in
                guard let self else {
                    cont.resume(returning: .unknown)
                    return
                }
                let st = self.central.state
                if st != .unknown && st != .resetting {
                    cont.resume(returning: st)
                    return
                }
                self.powerWaiters.append(cont)
                self.powerTimer?.cancel()
                let tw = DispatchWorkItem { [weak self] in
                    guard let self, !self.powerWaiters.isEmpty else { return }
                    let waiters = self.powerWaiters
                    self.powerWaiters.removeAll()
                    self.powerTimer = nil
                    waiters.forEach { $0.resume(returning: self.central.state) }
                }
                self.powerTimer = tw
                self.queue.asyncAfter(deadline: .now() + .milliseconds(timeoutMs), execute: tw)
            }
        }
    }

    private func connect(to peripheral: CBPeripheral) {
        central.stopScan()
        txPeripheral = peripheral
        peripheral.delegate = self
        central.connect(peripheral, options: nil)
    }

    private func finishTx(with result: Result<BleExchangeOutcome, Error>) {
        guard let cb = txCompletion else { return }
        cb(result)
    }

    private func abortActiveTransaction(error: Error) {
        if let cb = txCompletion {
            cb(.failure(error))
        }
    }

    private func sendNextChunk(on peripheral: CBPeripheral) {
        guard let writeChar = txWriteChar else {
            finishTx(with: .failure(GateApiError(code: "ERR_BLE_SERVICE", detail: "缺少 CMD_TX 特征")))
            return
        }
        guard txChunkIndex < txPendingChunks.count else { return }
        let chunk = txPendingChunks[txChunkIndex]
        if txChunkIndex == 0 {
            txOnBeforeSend?()
        }
        txChunkIndex += 1
        let writeType: CBCharacteristicWriteType = writeChar.properties.contains(.write) ? .withResponse : .withoutResponse
        if writeType == .withoutResponse && !peripheral.canSendWriteWithoutResponse {
            // Rewind index and wait for peripheralIsReady(toSendWriteWithoutResponse:).
            txChunkIndex -= 1
            return
        }
        peripheral.writeValue(chunk, for: writeChar, type: writeType)
        if writeType == .withoutResponse && txChunkIndex < txPendingChunks.count {
            sendNextChunk(on: peripheral)
        }
    }

    private static func nowMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }
}

extension BleClientManager: CBCentralManagerDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if central.state != .unknown && central.state != .resetting && !powerWaiters.isEmpty {
            powerTimer?.cancel()
            powerTimer = nil
            let waiters = powerWaiters
            powerWaiters.removeAll()
            waiters.forEach { $0.resume(returning: central.state) }
        }
        if central.state != .poweredOn {
            abortActiveTransaction(error: GateApiError(code: "ERR_BLE_OFF", detail: "蓝牙已关闭或未授权"))
        }
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        let mfrData = advertisementData[CBAdvertisementDataManufacturerDataKey] as? Data
        let mfrMac = GateBleConstants.parseManufacturerMacHex(mfrData)
        let svcDataDict = advertisementData[CBAdvertisementDataServiceDataKey] as? [CBUUID: Data]
        let svcFlags = GateBleConstants.parseServiceDataStatusFlags(svcDataDict?[CBUUID(string: "4D4A")])
        let rssiVal = RSSI.intValue

        if let mfrMac {
            discoveredPeripherals[mfrMac] = (peripheral, rssiVal, svcFlags, Self.nowMs())
        }

        // Probe completion — strictly match target MAC when mfr data is present or required.
        if let target = probeTargetId, let cb = probeDone {
            guard mfrMac == target else { return }
            let dt = Self.nowMs() - probeStartedAtMs
            setDiag(rssi: rssiVal, flags: svcFlags)
            cb(BleProbeOutcome(found: true, scanMs: dt, rssi: rssiVal, statusFlags: svcFlags, detail: "RSSI \(rssiVal) dBm"))
            return
        }

        // Active GATT connection match
        if txCompletion != nil && txPeripheral == nil {
            if let target = txTargetId {
                guard mfrMac == target else { return }
            } else if txPairMode {
                // In pair mode, prefer devices with PAIR_OPEN bit when advertising flags are present.
                if let flags = svcFlags, (flags & GateBleConstants.flagPairOpen) == 0 {
                    return
                }
            }
            setDiag(rssi: rssiVal, flags: svcFlags)
            connect(to: peripheral)
        }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        let woLen = peripheral.maximumWriteValueLength(for: .withoutResponse)
        let mtu = woLen > 0 ? (woLen + 3) : 23
        setDiag(mtu: max(23, min(mtu, 243)))
        peripheral.discoverServices([serviceUUID])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        finishTx(with: .failure(GateApiError(code: "ERR_BLE_CONNECT", detail: error?.localizedDescription ?? "蓝牙建连失败")))
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        if txPeripheral?.identifier == peripheral.identifier && txCompletion != nil {
            finishTx(with: .failure(GateApiError(code: "ERR_BLE_DISCONNECT", detail: error?.localizedDescription ?? "蓝牙连接已断开")))
        }
    }
}

extension BleClientManager: CBPeripheralDelegate {
    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        if let error {
            finishTx(with: .failure(GateApiError(code: "ERR_BLE_SERVICE", detail: error.localizedDescription)))
            return
        }
        guard let svc = peripheral.services?.first(where: { $0.uuid == serviceUUID }) else {
            finishTx(with: .failure(GateApiError(code: "ERR_BLE_SERVICE", detail: "未找到 MJGate 服务")))
            return
        }
        peripheral.discoverCharacteristics([infoUUID, txUUID, rxUUID], for: svc)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        if let error {
            finishTx(with: .failure(GateApiError(code: "ERR_BLE_SERVICE", detail: error.localizedDescription)))
            return
        }
        for c in service.characteristics ?? [] {
            if c.uuid == infoUUID { txInfoChar = c }
            if c.uuid == txUUID { txWriteChar = c }
            if c.uuid == rxUUID { txNotifyChar = c }
        }
        guard let rx = txNotifyChar, txInfoChar != nil, txWriteChar != nil else {
            finishTx(with: .failure(GateApiError(code: "ERR_BLE_SERVICE", detail: "缺少必要的 GATT 特征")))
            return
        }
        // Always subscribe CMD_RX Notify BEFORE reading challenge or writing CMD_TX.
        peripheral.setNotifyValue(true, for: rx)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == rxUUID else { return }
        if let error {
            finishTx(with: .failure(GateApiError(code: "ERR_BLE_NOTIFY", detail: error.localizedDescription)))
            return
        }
        guard characteristic.isNotifying, let info = txInfoChar else {
            finishTx(with: .failure(GateApiError(code: "ERR_BLE_NOTIFY", detail: "订阅回执通知失败")))
            return
        }
        peripheral.readValue(for: info)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        if let error {
            finishTx(with: .failure(GateApiError(code: "ERR_BLE_IO", detail: error.localizedDescription)))
            return
        }
        guard let data = characteristic.value else { return }

        if characteristic.uuid == infoUUID {
            do {
                let pkt = try GateBleConstants.parseInfoChallenge(data)
                setDiag(flags: pkt.statusFlags)
                if let target = txTargetId, pkt.deviceId != target {
                    finishTx(with: .failure(GateApiError(code: "ERR_BLE_WRONG_DEVICE", detail: "设备 ID 不匹配 (\(pkt.deviceId))")))
                    return
                }
                // Firmware v1.0.13+: BLE_FLAG_LOCKED_OUT tracks pair_bind PIN lockout only;
                // normal slot commands use independent (source, slot_id) buckets.
                if txPairMode && pkt.isLockedOut {
                    finishTx(with: .failure(GateApiError(code: "ERR_LOCKED_OUT", detail: "配对码错误次数过多，安全退避锁定中")))
                    return
                }
                if txPairMode && !pkt.isPairOpen {
                    finishTx(with: .failure(GateApiError(code: "ERR_PAIR_CLOSED", detail: "门控未开启配对窗（长按 K1 键 3 秒）")))
                    return
                }
                guard let builder = txBuildFrame else {
                    finishTx(with: .failure(GateApiError(code: "ERR_BLE_INTERNAL", detail: "帧构造器缺失")))
                    return
                }
                let frame = try builder(pkt.nonce)
                let woLen = peripheral.maximumWriteValueLength(for: .withoutResponse)
                let effectiveMtu = min(max(23, woLen > 0 ? woLen + 3 : 23), 243)
                setDiag(mtu: effectiveMtu)
                txPendingChunks = BleChunker.chunk(frame, mtu: effectiveMtu)
                txChunkIndex = 0
                sendNextChunk(on: peripheral)
            } catch {
                finishTx(with: .failure(error))
            }
            return
        }

        if characteristic.uuid == rxUUID {
            if let complete = txReassembler.feed(data) {
                let dt = Self.nowMs() - txStartedAtMs
                finishTx(with: .success(BleExchangeOutcome(
                    responseBytes: complete,
                    rssi: lastRssi,
                    mtu: lastMtu,
                    statusFlags: lastStatusFlags,
                    totalMs: dt
                )))
            }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == txUUID else { return }
        if let error {
            finishTx(with: .failure(GateApiError(code: "ERR_BLE_WRITE", detail: error.localizedDescription)))
            return
        }
        if txChunkIndex < txPendingChunks.count {
            sendNextChunk(on: peripheral)
        }
    }

    func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        guard txPeripheral?.identifier == peripheral.identifier,
              txChunkIndex < txPendingChunks.count else { return }
        sendNextChunk(on: peripheral)
    }
}
