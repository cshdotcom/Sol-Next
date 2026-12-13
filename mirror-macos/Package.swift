// swift-tools-version:6.0
import PackageDescription
let package = Package(name: "SolMirror", platforms: [.macOS(.v14)], targets: [
    .target(name:"MirrorCore"),
    .executableTarget(name:"SolMirror", dependencies:["MirrorCore"]),
    .testTarget(name:"MirrorCoreTests", dependencies:["MirrorCore"])
])
