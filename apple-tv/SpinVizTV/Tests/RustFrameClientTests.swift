// ABOUTME: Unit tests for rustFrame URL normalization + path joining (no network).

import XCTest

// Compiled into SpinVizTVLogicTests alongside Sources/RustFrameClient.swift
// (no app host / no @testable import SpinVizTV).

final class RustFrameClientTests: XCTestCase {
    func testNormalizeBaseAddsSchemeAndStripsSlash() {
        XCTAssertEqual(
            RustFrameClient.normalizeBase("192.168.1.10:8085"),
            "http://192.168.1.10:8085"
        )
        XCTAssertEqual(
            RustFrameClient.normalizeBase("http://192.168.1.10:8085/"),
            "http://192.168.1.10:8085"
        )
        XCTAssertEqual(RustFrameClient.normalizeBase("  "), "")
        XCTAssertTrue(RustFrameClient.defaultBaseURL.isEmpty)
    }

    func testResolveRelativeImageURL() {
        let url = RustFrameClient.resolveURL(
            base: "http://192.168.1.10:8085",
            pathOrURL: "/api/assets/abc/image?size=preview"
        )
        XCTAssertEqual(url?.absoluteString, "http://192.168.1.10:8085/api/assets/abc/image?size=preview")
    }

    func testResolveAbsoluteImageURLPassthrough() {
        let url = RustFrameClient.resolveURL(
            base: "http://base",
            pathOrURL: "https://cdn.example/img.jpg"
        )
        XCTAssertEqual(url?.absoluteString, "https://cdn.example/img.jpg")
    }

    func testDisplayModeDefaultIsVisualizer() {
        XCTAssertEqual(DisplayMode.fromStored(nil), .visualizer)
        XCTAssertEqual(DisplayMode.fromStored("photos"), .photos)
        XCTAssertEqual(DisplayMode.fromStored("nope"), .visualizer)
    }
}
