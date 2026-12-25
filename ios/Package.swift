// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "CodexGo",
    defaultLocalization: "zh-Hans",
    platforms: [
        .iOS(.v17),
        .macOS(.v14),
    ],
    products: [
        .library(
            name: "CodexGoCore",
            targets: ["CodexGoCore"]
        ),
    ],
    targets: [
        .target(
            name: "CodexGoCore",
            path: "Sources/CodexGoCore",
            swiftSettings: [
                .swiftLanguageMode(.v5),
            ]
        ),
        .target(
            name: "CodexGoState",
            dependencies: ["CodexGoCore"],
            path: "Sources/CodexGoApp",
            exclude: ["CodexGoApp.swift", "SettingsView.swift", "Info.plist"],
            sources: ["AppStore.swift"],
            swiftSettings: [.swiftLanguageMode(.v5)]
        ),
        .testTarget(
            name: "CodexGoCoreTests",
            dependencies: ["CodexGoCore", "CodexGoState"],
            path: "Tests/CodexGoCoreTests",
            swiftSettings: [
                .swiftLanguageMode(.v5),
            ]
        ),
    ]
)
