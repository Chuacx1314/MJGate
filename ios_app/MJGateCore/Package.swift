// swift-tools-version: 5.10
import PackageDescription

let package = Package(
    name: "MJGateCore",
    platforms: [
        .iOS(.v17),
        .macOS(.v14)
    ],
    products: [
        .library(
            name: "MJGateCore",
            targets: ["MJGateCore"]
        )
    ],
    targets: [
        .target(
            name: "MJGateCore",
            path: "Sources/MJGateCore"
        ),
        .testTarget(
            name: "MJGateCoreTests",
            dependencies: ["MJGateCore"],
            path: "Tests/MJGateCoreTests"
        )
    ]
)
