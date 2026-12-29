// ABOUTME: Device-tier mesh mapping — Apple TV HD keeps the conservative 32x24
// ABOUTME: mesh; every 4K model and unknown-future hardware gets 48x36.

import XCTest

final class DeviceTierTests: XCTestCase {
    func testAppleTVHDKeepsSmallMesh() {
        let mesh = DeviceTier.meshSize(forModel: "AppleTV5,3")
        XCTAssertEqual(mesh.width, 32)
        XCTAssertEqual(mesh.height, 24)
    }

    func testAppleTV4KModelsGetHighMesh() {
        for model in ["AppleTV6,2", "AppleTV11,1", "AppleTV14,1"] {
            let mesh = DeviceTier.meshSize(forModel: model)
            XCTAssertEqual(mesh.width, 48, "model \(model)")
            XCTAssertEqual(mesh.height, 36, "model \(model)")
        }
    }

    func testUnknownFutureModelDefaultsToHighMesh() {
        let mesh = DeviceTier.meshSize(forModel: "AppleTV15,1")
        XCTAssertEqual(mesh.width, 48)
        XCTAssertEqual(mesh.height, 36)
    }

    func testSimulatorArchStringsDefaultToHighMesh() {
        for model in ["arm64", "x86_64"] {
            let mesh = DeviceTier.meshSize(forModel: model)
            XCTAssertEqual(mesh.width, 48, "model \(model)")
            XCTAssertEqual(mesh.height, 36, "model \(model)")
        }
    }

    func testTierLabelMatchesMesh() {
        XCTAssertEqual(DeviceTier.tierLabel(forModel: "AppleTV5,3"), "32x24")
        XCTAssertEqual(DeviceTier.tierLabel(forModel: "AppleTV14,1"), "48x36")
    }

    func testCurrentModelIsNonEmpty() {
        XCTAssertFalse(DeviceTier.currentModel.isEmpty)
    }
}
