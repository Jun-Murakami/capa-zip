// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "CapaZip",
    platforms: [.iOS(.v15)],
    products: [
        .library(
            name: "CapaZip",
            targets: ["ZipPlugin"])
    ],
    dependencies: [
        .package(url: "https://github.com/ionic-team/capacitor-swift-pm.git", "6.0.0"..<"9.0.0"),
        // ZipArchive 2.5 and later require iOS 15.5, above the iOS 15.0 default of Capacitor 8 apps
        .package(url: "https://github.com/ZipArchive/ZipArchive.git", .upToNextMinor(from: "2.4.3"))
    ],
    targets: [
        .target(
            name: "ZipPlugin",
            dependencies: [
                .product(name: "Capacitor", package: "capacitor-swift-pm"),
                .product(name: "Cordova", package: "capacitor-swift-pm"),
                .product(name: "ZipArchive", package: "ZipArchive")
            ],
            path: "ios/Plugin")
    ]
)
