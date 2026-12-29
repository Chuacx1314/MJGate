import MapKit
import MJGateCore
import SwiftUI

struct GateMapPickerView: View {
    @Environment(AppModel.self) private var appModel

    @State private var selectedCoord: CLLocationCoordinate2D?
    @State private var radiusM: Double = Double(GateDeviceProfile.defaultGeofenceRadiusM)
    @State private var cameraPosition: MapCameraPosition = .automatic
    @State private var mapStyleIndex = 0 // 0 standard, 1 imagery, 2 hybrid
    @State private var isLocating = false
    @State private var feedbackText: String?
    @State private var feedbackIsError = false

    var body: some View {
        VStack(spacing: 0) {
            MapReader { proxy in
                Map(position: $cameraPosition) {
                    if let coord = selectedCoord {
                        Marker("门控位置", coordinate: coord)
                            .tint(Color.mjSage)
                        MapCircle(center: coord, radius: radiusM)
                            .foregroundStyle(Color.mjSage.opacity(0.18))
                            .stroke(Color.mjSage, lineWidth: 2)
                    }
                    UserAnnotation()
                }
                .mapStyle(currentMapStyle)
                .mapControls {
                    MapCompass()
                    MapScaleView()
                }
                .onTapGesture { screenPt in
                    if let coord = proxy.convert(screenPt, from: .local) {
                        selectedCoord = CLLocationCoordinate2D(
                            latitude: GeoMath.roundCoord5(coord.latitude),
                            longitude: GeoMath.roundCoord5(coord.longitude)
                        )
                        HapticsManager.shared.selection()
                    }
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)

            Form {
                if let feedbackText {
                    Section {
                        Label(feedbackText, systemImage: feedbackIsError ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                            .font(.footnote)
                            .foregroundStyle(feedbackIsError ? Color.mjCoralText : Color.mjSageText)
                    }
                }

                Section {
                    Picker("底图样式", selection: $mapStyleIndex) {
                        Text("标准").tag(0)
                        Text("卫星").tag(1)
                        Text("混合").tag(2)
                    }
                    .pickerStyle(.segmented)

                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Text("围栏半径")
                            Spacer()
                            Text("\(Int(radiusM)) m")
                                .monospacedDigit()
                                .foregroundStyle(.secondary)
                        }
                        Slider(value: $radiusM, in: 100...5000, step: 50)
                            .tint(.mjSage)
                    }

                    if let c = selectedCoord {
                        LabeledContent("坐标", value: String(format: "%.5f, %.5f", c.latitude, c.longitude))
                    } else {
                        Text("轻点上方地图设置门控中心坐标，或使用当前位置。")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }

                    HStack {
                        Button {
                            Task { await captureCurrent() }
                        } label: {
                            HStack(spacing: 6) {
                                if isLocating { ProgressView().controlSize(.mini) }
                                Label("使用当前位置", systemImage: "location.fill")
                            }
                        }
                        .buttonStyle(.borderless)
                        .disabled(isLocating)

                        Spacer()

                        if selectedCoord != nil {
                            Button("清除", role: .destructive) {
                                selectedCoord = nil
                                feedbackText = nil
                            }
                            .buttonStyle(.borderless)
                        }
                    }
                } footer: {
                    Text("远离围栏半径时自动跳过 BLE 与非 VPN 局域网，直接走远程 HTTPS 通道。")
                }
            }
            .frame(height: 290)
        }
        .navigationTitle("GPS 地理围栏")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                Button("保存") { save() }
                    .fontWeight(.semibold)
            }
        }
        .onAppear {
            hydrate()
        }
    }

    private var currentMapStyle: MapStyle {
        switch mapStyleIndex {
        case 1: return .imagery(elevation: .realistic)
        case 2: return .hybrid(elevation: .realistic)
        default: return .standard
        }
    }

    private func hydrate() {
        guard let dev = appModel.store.activeDevice else { return }
        radiusM = Double(GateDeviceProfile.clampGeofenceRadius(dev.geofenceRadiusM))
        if let lat = dev.gateLat, let lng = dev.gateLng, dev.hasGateLocation {
            let coord = CLLocationCoordinate2D(latitude: lat, longitude: lng)
            selectedCoord = coord
            cameraPosition = .region(MKCoordinateRegion(center: coord, latitudinalMeters: max(600, radiusM * 3), longitudinalMeters: max(600, radiusM * 3)))
        } else {
            appModel.router.location.requestPermissionIfNeeded()
        }
    }

    private func captureCurrent() async {
        isLocating = true
        defer { isLocating = false }
        guard let fix = await appModel.router.location.captureCurrentLocation() else {
            setFeedback("无法获取当前位置，请在系统设置开启定位权限", error: true)
            return
        }
        let coord = CLLocationCoordinate2D(latitude: fix.lat, longitude: fix.lng)
        selectedCoord = coord
        withAnimation {
            cameraPosition = .region(MKCoordinateRegion(center: coord, latitudinalMeters: max(600, radiusM * 3), longitudinalMeters: max(600, radiusM * 3)))
        }
        HapticsManager.shared.successDoublePulse()
        setFeedback("已定位（精度约 \(fix.accuracyM)m）", error: false)
    }

    private func save() {
        guard let dev = appModel.store.activeDevice else { return }
        appModel.store.updateGateLocation(
            id: dev.id,
            lat: selectedCoord?.latitude,
            lng: selectedCoord?.longitude,
            radiusM: Int(radiusM)
        )
        appModel.router.invalidateProbes(profileId: dev.id)
        HapticsManager.shared.successDoublePulse()
        setFeedback(selectedCoord == nil ? "已清除门控地理围栏" : "✓ 已保存 GPS 围栏（\(Int(radiusM))m）", error: false)
    }

    private func setFeedback(_ msg: String, error: Bool) {
        feedbackText = msg
        feedbackIsError = error
    }
}
