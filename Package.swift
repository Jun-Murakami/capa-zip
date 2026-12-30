// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "CapaZip",
    platforms: [.iOS(.v16)],
    products: [
        .library(
            name: "CapaZip",
            targets: ["ZipPlugin"])
    ],
    dependencies: [
        .package(url: "https://github.com/ionic-team/capacitor.git", from: "9.0.0"),
        .package(url: "https://github.com/ZipArchive/ZipArchive.git", from: "2.6.0")
    ],
    targets: [
        .target(
            name: "ZipPlugin",
            dependencies: [
                .product(name: "Capacitor", package: "capacitor"),
                .product(name: "ZipArchive", package: "ZipArchive")
            ],
            path: "ios/Plugin")
    ]
)
