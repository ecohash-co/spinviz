// ABOUTME: Store-surface gating — doorbell hidden on device, photos host not defaulted.

import XCTest

final class StoreSurfaceTests: XCTestCase {
    func testDoorbellHiddenOnDeviceBinaries() {
        XCTAssertFalse(StoreSurface.doorbellExposed(simulator: false),
                       "App Store / TestFlight device builds must not show doorbell/camera")
    }

    func testDoorbellAvailableOnSimulatorForTests() {
        XCTAssertTrue(StoreSurface.doorbellExposed(simulator: true))
    }

    func testEmptyRustFrameHostIsNotConfigured() {
        XCTAssertFalse(RustFrameClient.isConfigured(""))
        XCTAssertFalse(RustFrameClient.isConfigured("   "))
        XCTAssertEqual(RustFrameClient.normalizeBase(""), "")
        XCTAssertEqual(RustFrameClient.normalizeBase("  "), "")
        XCTAssertTrue(RustFrameClient.defaultBaseURL.isEmpty,
                      "must not ship a homelab rustFrame URL as the default")
    }

    func testConfiguredRustFrameHostStillNormalizes() {
        XCTAssertTrue(RustFrameClient.isConfigured("192.168.1.10:8085"))
        XCTAssertEqual(
            RustFrameClient.normalizeBase("192.168.1.10:8085"),
            "http://192.168.1.10:8085"
        )
    }
}
