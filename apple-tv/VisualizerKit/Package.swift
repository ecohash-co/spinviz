// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "VisualizerKit",
    platforms: [
        .tvOS(.v16)
    ],
    products: [
        .library(
            name: "VisualizerKit",
            targets: ["VisualizerKit"]
        )
    ],
    targets: [
        .target(
            name: "VisualizerKit",
            path: "Sources"
        )
    ]
)
