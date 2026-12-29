import CoreBluetooth
import Foundation
import MJGateCore
import Observation

// MARK: - BLE Key Share Peripheral (Sender: iPhone/iPad broadcasts 6-digit PIN share)

@Observable
final class BleSharePeripheral: NSObject, @unchecked Sendable {
    var statusText: String = "未开启"
    var sessionPin: String = ""
    var isAdvertising: Bool = false
    var isLocked: Bool = false
    var transferredSuccessfully: Bool = false

    private let svcUUID = CBUUID(string: BleShareProtocol.shareServiceUUIDString)
    private let nonceUUID = CBUUID(string: BleShareProtocol.shareNonceUUIDString)
    private let reqUUID = CBUUID(string: BleShareProtocol.shareReqUUIDString)
    private let respUUID = CBUUID(string: BleShareProtocol.shareRespUUIDString)

    private let queue = DispatchQueue(label: "com.mjgate.bleshare.peripheral")
    private var manager: CBPeripheralManager?
    private var respChar: CBMutableCharacteristic?
    private var shareToken: String = ""
    private var sessionNonce: Data = Data()
    private var failedAttempts: Int = 0
    private var reqReassembler = BleChunker.Reassembler(maxFrameLen: GateCrypto.maxFrameLength)
    private var notifyQueue: [Data] = []
    private var subscribedCentral: CBCentral?
    private var pendingStart = false
    private var lockedInternal = false
    private var completedInternal = false

    deinit {
        manager?.stopAdvertising()
    }

    func start(shareToken: String) {
        let pin = BleShareProtocol.generateSessionPin()
        let nonce = BleShareProtocol.generateNonce()
        DispatchQueue.main.async {
            self.sessionPin = pin
            self.isLocked = false
            self.transferredSuccessfully = false
            self.statusText = "正在初始化蓝牙广播..."
        }
        queue.async { [weak self] in
            guard let self else { return }
            self.shareToken = shareToken
            self.sessionPin = pin
            self.sessionNonce = nonce
            self.failedAttempts = 0
            self.lockedInternal = false
            self.completedInternal = false
            self.reqReassembler.reset()
            self.notifyQueue.removeAll()
            self.pendingStart = true

            if self.manager == nil {
                self.manager = CBPeripheralManager(delegate: self, queue: self.queue)
            } else if self.manager?.state == .poweredOn {
                self.setupAndAdvertise()
            } else if let mgr = self.manager, mgr.state != .unknown && mgr.state != .resetting {
                DispatchQueue.main.async {
                    self.isAdvertising = false
                    self.statusText = mgr.state == .unauthorized ? "请在系统设置授权蓝牙" : "请先开启系统蓝牙"
                }
            }
        }
    }

    func stop() {
        queue.async { [weak self] in
            guard let self else { return }
            self.pendingStart = false
            self.shareToken = ""
            self.manager?.stopAdvertising()
            self.manager?.removeAllServices()
            self.notifyQueue.removeAll()
            self.subscribedCentral = nil
            let done = self.completedInternal
            DispatchQueue.main.async {
                self.isAdvertising = false
                if !done {
                    self.statusText = "已停止广播"
                }
            }
        }
    }

    private func setupAndAdvertise() {
        guard let mgr = manager, mgr.state == .poweredOn else { return }
        mgr.removeAllServices()

        let nonceChar = CBMutableCharacteristic(
            type: nonceUUID,
            properties: [.read],
            value: nil,
            permissions: [.readable]
        )
        let reqChar = CBMutableCharacteristic(
            type: reqUUID,
            properties: [.write, .writeWithoutResponse],
            value: nil,
            permissions: [.writeable]
        )
        let rsp = CBMutableCharacteristic(
            type: respUUID,
            properties: [.notify],
            value: nil,
            permissions: [.readable]
        )
        self.respChar = rsp
        let svc = CBMutableService(type: svcUUID, primary: true)
        svc.characteristics = [nonceChar, reqChar, rsp]
        mgr.add(svc)
    }

    private func flushNotifyQueue() {
        guard let mgr = manager, let rsp = respChar else { return }
        while !notifyQueue.isEmpty {
            let chunk = notifyQueue[0]
            let targets = subscribedCentral.map { [$0] }
            let ok = mgr.updateValue(chunk, for: rsp, onSubscribedCentrals: targets)
            if ok {
                notifyQueue.removeFirst()
            } else {
                break // wait for peripheralManagerIsReady(toUpdateSubscribers:)
            }
        }
    }

    private func sendResponsePackets(_ packets: [Data]) {
        notifyQueue.append(contentsOf: packets)
        flushNotifyQueue()
    }
}

extension BleSharePeripheral: CBPeripheralManagerDelegate {
    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        if peripheral.state == .poweredOn && pendingStart {
            setupAndAdvertise()
        } else if peripheral.state != .poweredOn {
            DispatchQueue.main.async {
                self.isAdvertising = false
                self.statusText = peripheral.state == .unauthorized ? "请在系统设置授权蓝牙" : "请先开启系统蓝牙"
            }
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        if let error {
            DispatchQueue.main.async { self.statusText = "创建服务失败：\(error.localizedDescription)" }
            return
        }
        peripheral.startAdvertising([
            CBAdvertisementDataServiceUUIDsKey: [svcUUID],
            CBAdvertisementDataLocalNameKey: "MJGateShare"
        ])
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        DispatchQueue.main.async {
            if let error {
                self.isAdvertising = false
                self.statusText = "广播失败：\(error.localizedDescription)"
            } else {
                self.isAdvertising = true
                self.statusText = "等待接收端输入 6 位配对码..."
            }
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        if characteristic.uuid == respUUID && subscribedCentral == nil {
            subscribedCentral = central
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        if characteristic.uuid == respUUID && subscribedCentral?.identifier == central.identifier {
            subscribedCentral = nil
            notifyQueue.removeAll()
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        guard request.characteristic.uuid == nonceUUID else {
            peripheral.respond(to: request, withResult: .attributeNotFound)
            return
        }
        do {
            let pkt = try BleShareProtocol.buildNoncePacket(sessionNonce)
            if request.offset >= pkt.count {
                peripheral.respond(to: request, withResult: .invalidOffset)
                return
            }
            request.value = pkt.subdata(in: request.offset..<pkt.count)
            peripheral.respond(to: request, withResult: .success)
        } catch {
            peripheral.respond(to: request, withResult: .unlikelyError)
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        for req in requests {
            guard req.characteristic.uuid == reqUUID, let value = req.value else {
                peripheral.respond(to: req, withResult: .attributeNotFound)
                continue
            }
            peripheral.respond(to: req, withResult: .success)
            if completedInternal {
                continue
            }
            if lockedInternal {
                sendResponsePackets([BleShareProtocol.makeLockedMarker()])
                continue
            }
            guard let frame = reqReassembler.feed(value) else {
                continue
            }
            let ok = BleShareProtocol.verifyPullRequest(pin: sessionPin, expectedNonce: sessionNonce, reqFrame: frame)
            if !ok {
                failedAttempts += 1
                let remaining = max(0, BleShareProtocol.maxPinAttempts - failedAttempts)
                if remaining == 0 {
                    lockedInternal = true
                    shareToken = ""
                    DispatchQueue.main.async { [weak self] in
                        self?.isLocked = true
                        self?.statusText = "错误次数过多，本次广播已锁定"
                    }
                    sendResponsePackets([BleShareProtocol.makeLockedMarker()])
                } else {
                    DispatchQueue.main.async { [weak self] in
                        self?.statusText = "配对码错误，剩余 \(remaining) 次机会"
                    }
                    sendResponsePackets([BleShareProtocol.makeAuthFailedMarker(remainingAttempts: remaining)])
                }
                continue
            }
            do {
                let respFrame = try BleShareProtocol.sealTokenResponse(pin: sessionPin, reqNonce: sessionNonce, shareToken: shareToken)
                let mtu = min((subscribedCentral?.maximumUpdateValueLength ?? 20) + 3, 243)
                let packets = BleChunker.chunk(respFrame, mtu: max(23, mtu))
                sendResponsePackets(packets)
                completedInternal = true
                shareToken = ""
                peripheral.stopAdvertising()
                DispatchQueue.main.async { [weak self] in
                    self?.transferredSuccessfully = true
                    self?.isAdvertising = false
                    self?.statusText = "✓ 已安全发送钥匙"
                }
            } catch {
                DispatchQueue.main.async { [weak self] in
                    self?.statusText = "打包失败：\(error.localizedDescription)"
                }
            }
        }
    }

    func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        flushNotifyQueue()
    }
}

// MARK: - BLE Key Share Central (Receiver: scans sender & pulls MJG1: using 6-digit PIN)

final class BleShareCentral: NSObject, @unchecked Sendable {
    private let svcUUID = CBUUID(string: BleShareProtocol.shareServiceUUIDString)
    private let nonceUUID = CBUUID(string: BleShareProtocol.shareNonceUUIDString)
    private let reqUUID = CBUUID(string: BleShareProtocol.shareReqUUIDString)
    private let respUUID = CBUUID(string: BleShareProtocol.shareRespUUIDString)

    private let queue = DispatchQueue(label: "com.mjgate.bleshare.central")
    private var central: CBCentralManager!
    private var powerWaiters: [CheckedContinuation<CBManagerState, Never>] = []

    private var pin = ""
    private var activePeripheral: CBPeripheral?
    private var nonceChar: CBCharacteristic?
    private var reqChar: CBCharacteristic?
    private var respChar: CBCharacteristic?
    private var sessionNonce = Data()
    private var reassembler = BleChunker.Reassembler(maxFrameLen: BleShareProtocol.maxShareFrameLen)
    private var completion: ((Result<String, Error>) -> Void)?
    private var timeoutItem: DispatchWorkItem?
    private var pendingChunks: [Data] = []
    private var chunkIdx = 0

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: queue, options: [CBCentralManagerOptionShowPowerAlertKey: false])
    }

    func pullShareToken(pin: String, timeoutMs: Int = 15_000) async throws -> String {
        let cleanPin = pin.trimmingCharacters(in: .whitespacesAndNewlines)
        guard cleanPin.count == 6, cleanPin.allSatisfy({ $0.isNumber }) else {
            throw GateApiError(code: "ERR_BAD_PARAM", detail: "请输入 6 位数字配对码")
        }
        let st = await waitForPowerOn()
        guard st == .poweredOn else {
            throw GateApiError(code: "ERR_BLE_OFF", detail: "请先开启系统蓝牙并授予权限")
        }
        return try await withCheckedThrowingContinuation { cont in
            queue.async { [weak self] in
                guard let self else {
                    cont.resume(throwing: GateApiError(code: "ERR_BLE_INTERNAL", detail: "接收器已释放"))
                    return
                }
                self.finish(with: .failure(GateApiError(code: "ERR_BLE_CANCELLED", detail: "已取消")))
                self.pin = cleanPin
                self.reassembler.reset()
                self.nonceChar = nil
                self.reqChar = nil
                self.respChar = nil
                self.pendingChunks = []
                self.chunkIdx = 0
                self.completion = { result in
                    self.timeoutItem?.cancel()
                    self.timeoutItem = nil
                    self.central.stopScan()
                    if let p = self.activePeripheral {
                        self.central.cancelPeripheralConnection(p)
                    }
                    self.activePeripheral = nil
                    self.completion = nil
                    cont.resume(with: result)
                }
                let t = DispatchWorkItem { [weak self] in
                    self?.finish(with: .failure(GateApiError(code: "ERR_BLE_TIMEOUT", detail: "未找到发送端或传输超时")))
                }
                self.timeoutItem = t
                self.queue.asyncAfter(deadline: .now() + .milliseconds(timeoutMs), execute: t)
                self.central.scanForPeripherals(withServices: [self.svcUUID], options: nil)
            }
        }
    }

    func cancel() {
        queue.async { [weak self] in
            self?.finish(with: .failure(GateApiError(code: "ERR_BLE_CANCELLED", detail: "已取消")))
        }
    }

    private func waitForPowerOn() async -> CBManagerState {
        if central.state != .unknown && central.state != .resetting {
            return central.state
        }
        return await withCheckedContinuation { cont in
            queue.async { [weak self] in
                guard let self else { cont.resume(returning: .unknown); return }
                if self.central.state != .unknown && self.central.state != .resetting {
                    cont.resume(returning: self.central.state)
                    return
                }
                self.powerWaiters.append(cont)
                self.queue.asyncAfter(deadline: .now() + .milliseconds(1500)) { [weak self] in
                    guard let self, !self.powerWaiters.isEmpty else { return }
                    let ws = self.powerWaiters
                    self.powerWaiters.removeAll()
                    ws.forEach { $0.resume(returning: self.central.state) }
                }
            }
        }
    }

    private func finish(with result: Result<String, Error>) {
        guard let cb = completion else { return }
        cb(result)
    }

    private func sendNextChunk(_ peripheral: CBPeripheral) {
        guard let reqChar, chunkIdx < pendingChunks.count else { return }
        let chunk = pendingChunks[chunkIdx]
        chunkIdx += 1
        let type: CBCharacteristicWriteType = reqChar.properties.contains(.write) ? .withResponse : .withoutResponse
        peripheral.writeValue(chunk, for: reqChar, type: type)
        if type == .withoutResponse && chunkIdx < pendingChunks.count {
            sendNextChunk(peripheral)
        }
    }
}

extension BleShareCentral: CBCentralManagerDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if central.state != .unknown && central.state != .resetting && !powerWaiters.isEmpty {
            let ws = powerWaiters
            powerWaiters.removeAll()
            ws.forEach { $0.resume(returning: central.state) }
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard completion != nil, activePeripheral == nil else { return }
        central.stopScan()
        activePeripheral = peripheral
        peripheral.delegate = self
        central.connect(peripheral, options: nil)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        peripheral.discoverServices([svcUUID])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        finish(with: .failure(GateApiError(code: "ERR_BLE_CONNECT", detail: error?.localizedDescription ?? "连接发送端失败")))
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        if activePeripheral?.identifier == peripheral.identifier && completion != nil {
            finish(with: .failure(GateApiError(code: "ERR_BLE_DISCONNECT", detail: "发送端已断开连接")))
        }
    }
}

extension BleShareCentral: CBPeripheralDelegate {
    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard error == nil, let svc = peripheral.services?.first(where: { $0.uuid == svcUUID }) else {
            finish(with: .failure(GateApiError(code: "ERR_BLE_SERVICE", detail: "未找到钥匙分享服务")))
            return
        }
        peripheral.discoverCharacteristics([nonceUUID, reqUUID, respUUID], for: svc)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        for c in service.characteristics ?? [] {
            if c.uuid == nonceUUID { nonceChar = c }
            if c.uuid == reqUUID { reqChar = c }
            if c.uuid == respUUID { respChar = c }
        }
        guard let resp = respChar, nonceChar != nil, reqChar != nil else {
            finish(with: .failure(GateApiError(code: "ERR_BLE_SERVICE", detail: "发送端特征不完整")))
            return
        }
        peripheral.setNotifyValue(true, for: resp)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == respUUID else { return }
        guard error == nil, characteristic.isNotifying, let nonceChar else {
            finish(with: .failure(GateApiError(code: "ERR_BLE_NOTIFY", detail: "无法订阅传输通道")))
            return
        }
        peripheral.readValue(for: nonceChar)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        if let error {
            finish(with: .failure(GateApiError(code: "ERR_BLE_IO", detail: error.localizedDescription)))
            return
        }
        guard let data = characteristic.value else { return }
        if characteristic.uuid == nonceUUID {
            do {
                sessionNonce = try BleShareProtocol.parseNoncePacket(data)
                let reqFrame = try BleShareProtocol.sealPullRequest(pin: pin, sessionNonce: sessionNonce)
                let mtu = min(max(20, peripheral.maximumWriteValueLength(for: .withResponse)) + 3, 243)
                pendingChunks = BleChunker.chunk(reqFrame, mtu: max(23, mtu))
                chunkIdx = 0
                sendNextChunk(peripheral)
            } catch {
                finish(with: .failure(error))
            }
            return
        }
        if characteristic.uuid == respUUID {
            if data.count == 2 {
                let bytes = Array(data)
                if bytes[0] == BleShareProtocol.ctrlAuthFailed {
                    finish(with: .failure(GateApiError(code: "ERR_AUTH_FAILED", detail: "配对码错误，发送端剩余 \(bytes[1]) 次机会")))
                    return
                }
                if bytes[0] == BleShareProtocol.ctrlLocked {
                    finish(with: .failure(GateApiError(code: "ERR_LOCKED_OUT", detail: "发送端已锁定，请对方重新开启蓝牙广播")))
                    return
                }
            }
            if let complete = reassembler.feed(data) {
                do {
                    let tok = try BleShareProtocol.openVerifiedTokenResponse(pin: pin, reqNonce: sessionNonce, respFrame: complete)
                    finish(with: .success(tok))
                } catch {
                    finish(with: .failure(error))
                }
            }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == reqUUID else { return }
        if let error {
            finish(with: .failure(GateApiError(code: "ERR_BLE_WRITE", detail: error.localizedDescription)))
            return
        }
        if chunkIdx < pendingChunks.count {
            sendNextChunk(peripheral)
        }
    }
}
