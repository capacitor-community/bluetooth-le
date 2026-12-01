// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "CapacitorCommunityBluetoothLe",
    platforms: [.iOS(.v16)],
    products: [
        .library(
            name: "CapacitorCommunityBluetoothLe",
            targets: ["BluetoothLe"])
    ],
    dependencies: [
        .package(url: "https://github.com/ionic-team/capacitor.git", from: "9.0.0")
    ],
    targets: [
        .target(
            name: "BluetoothLe",
            dependencies: [
                .product(name: "Capacitor", package: "capacitor")
            ],
            path: "ios/Sources/BluetoothLe"),
        .testTarget(
            name: "BluetoothLeTests",
            dependencies: ["BluetoothLe"],
            path: "ios/Tests/BluetoothLeTests")
    ]
)