import CoreLocation
import Foundation
import MJGateCore

/// Non-blocking CoreLocation helper for GPS geofence routing & single-fix map capture.
final class LocationManager: NSObject, @unchecked Sendable {
    private let manager = CLLocationManager()
    private let lock = NSLock()
    private var fixWaiter: CheckedContinuation<CLLocation?, Never>?
    private var timeoutWork: DispatchWorkItem?
    private var authWaiters: [CheckedContinuation<CLAuthorizationStatus, Never>] = []

    override init() {
        super.init()
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.manager.delegate = self
            self.manager.desiredAccuracy = kCLLocationAccuracyHundredMeters
        }
    }

    var authorizationStatus: CLAuthorizationStatus {
        manager.authorizationStatus
    }

    var hasLocationPermission: Bool {
        let st = manager.authorizationStatus
        return st == .authorizedWhenInUse || st == .authorizedAlways
    }

    var authorizationSummary: String {
        switch manager.authorizationStatus {
        case .authorizedWhenInUse: return "使用期间已授权"
        case .authorizedAlways: return "始终已授权"
        case .denied: return "已拒绝"
        case .restricted: return "受限制"
        case .notDetermined: return "未请求"
        @unknown default: return "未知"
        }
    }

    func requestPermissionIfNeeded() {
        if manager.authorizationStatus == .notDetermined {
            DispatchQueue.main.async { [weak self] in
                self?.manager.requestWhenInUseAuthorization()
            }
        }
    }

    /// Strictly non-blocking evaluation using cached OS location (<5 min, <=1000m accuracy).
    func evaluateZone(for profile: GateDeviceProfile) -> GeoCheckResult {
        let radius = GateDeviceProfile.clampGeofenceRadius(profile.geofenceRadiusM)
        guard profile.hasGateLocation else {
            return GeoCheckResult(zone: .unknown, radiusMeters: radius, note: "未设置门控位置")
        }
        guard hasLocationPermission else {
            return GeoCheckResult(zone: .unknown, radiusMeters: radius, note: "未授予定位权限")
        }
        guard let loc = manager.location else {
            return GeoCheckResult(zone: .unknown, radiusMeters: radius, note: "暂无缓存定位")
        }
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        let fixMs = Int64(loc.timestamp.timeIntervalSince1970 * 1000)
        let ageMs = GeoMath.normalizeFixAgeMs(nowMs: nowMs, fixTimeMs: fixMs)
        let acc = GeoMath.normalizeAccuracyM(hasAccuracy: loc.horizontalAccuracy > 0, rawAccuracy: loc.horizontalAccuracy)
        return GeoMath.evaluateZone(
            phoneLat: loc.coordinate.latitude,
            phoneLng: loc.coordinate.longitude,
            accuracyM: acc,
            ageMs: ageMs,
            gateLat: profile.gateLat,
            gateLng: profile.gateLng,
            radiusM: radius
        )
    }

    func captureCurrentLocation(timeoutSec: TimeInterval = 8.0) async -> (lat: Double, lng: Double, accuracyM: Int)? {
        if authorizationStatus == .notDetermined {
            let status: CLAuthorizationStatus = await withCheckedContinuation { cont in
                DispatchQueue.main.async { [weak self] in
                    guard let self else {
                        cont.resume(returning: .denied)
                        return
                    }
                    if self.manager.authorizationStatus != .notDetermined {
                        cont.resume(returning: self.manager.authorizationStatus)
                        return
                    }
                    self.lock.lock()
                    self.authWaiters.append(cont)
                    self.lock.unlock()
                    self.manager.requestWhenInUseAuthorization()
                }
            }
            guard status == .authorizedWhenInUse || status == .authorizedAlways else { return nil }
        } else if !hasLocationPermission {
            return nil
        }
        let loc: CLLocation? = await withCheckedContinuation { cont in
            DispatchQueue.main.async { [weak self] in
                guard let self else {
                    cont.resume(returning: nil)
                    return
                }
                self.lock.lock()
                if let prev = self.fixWaiter {
                    self.timeoutWork?.cancel()
                    self.fixWaiter = nil
                    self.lock.unlock()
                    prev.resume(returning: nil)
                } else {
                    self.lock.unlock()
                }
                self.lock.lock()
                self.fixWaiter = cont
                let work = DispatchWorkItem { [weak self] in
                    self?.completeWaiter(with: nil)
                }
                self.timeoutWork = work
                self.lock.unlock()

                self.manager.desiredAccuracy = kCLLocationAccuracyBest
                self.manager.requestLocation()
                DispatchQueue.main.asyncAfter(deadline: .now() + timeoutSec, execute: work)
            }
        }
        DispatchQueue.main.async { [weak self] in
            self?.manager.desiredAccuracy = kCLLocationAccuracyHundredMeters
        }
        guard let loc else { return nil }
        let acc = max(1, Int(GeoMath.normalizeAccuracyM(hasAccuracy: loc.horizontalAccuracy > 0, rawAccuracy: loc.horizontalAccuracy)))
        return (GeoMath.roundCoord5(loc.coordinate.latitude), GeoMath.roundCoord5(loc.coordinate.longitude), acc)
    }

    private func completeWaiter(with location: CLLocation?) {
        lock.lock()
        timeoutWork?.cancel()
        timeoutWork = nil
        let cont = fixWaiter
        fixWaiter = nil
        lock.unlock()
        cont?.resume(returning: location)
    }
}

extension LocationManager: CLLocationManagerDelegate {
    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        if let last = locations.last {
            completeWaiter(with: last)
        }
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let st = manager.authorizationStatus
        guard st != .notDetermined else { return }
        lock.lock()
        let waiters = authWaiters
        authWaiters.removeAll()
        lock.unlock()
        waiters.forEach { $0.resume(returning: st) }
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        completeWaiter(with: nil)
    }
}
