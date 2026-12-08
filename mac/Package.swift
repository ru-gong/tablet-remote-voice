// swift-tools-version: 5.10
import PackageDescription

let coreTargets: [Target] = [
    .target(name: "TabletVoiceCore", path: "Sources/TabletVoiceCore"),
    .testTarget(
        name: "TabletVoiceCoreTests",
        dependencies: ["TabletVoiceCore"],
        path: "Tests/TabletVoiceCoreTests"
    ),
]

#if os(macOS)
let platformTargets: [Target] = [
    .executableTarget(
        name: "TabletVoiceReceiver",
        dependencies: ["TabletVoiceCore"],
        path: "Sources/TabletVoiceMac",
        linkerSettings: [
            .linkedFramework("AppKit"),
            .linkedFramework("CoreAudio"),
            .linkedFramework("AudioToolbox"),
            .linkedFramework("ApplicationServices"),
            .linkedFramework("CoreGraphics"),
        ]
    ),
]
let products: [Product] = [
    .library(name: "TabletVoiceCore", targets: ["TabletVoiceCore"]),
    .executable(name: "TabletVoiceReceiver", targets: ["TabletVoiceReceiver"]),
]
let package = Package(
    name: "TabletVoiceReceiver",
    platforms: [.macOS(.v12)],
    products: products,
    targets: coreTargets + platformTargets
)
#else
let platformTargets: [Target] = []
let products: [Product] = [
    .library(name: "TabletVoiceCore", targets: ["TabletVoiceCore"]),
]
let package = Package(
    name: "TabletVoiceReceiver",
    products: products,
    targets: coreTargets + platformTargets
)
#endif
