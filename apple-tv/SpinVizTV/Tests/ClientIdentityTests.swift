// ABOUTME: Tests for the player-name derivation — the descriptive default MA shows for
// ABOUTME: this TV ("Living Room SpinViz" style) across real, generic, and empty names.

import XCTest

final class ClientIdentityTests: XCTestCase {
    func testRoomNameGetsSpinVizSuffix() {
        XCTAssertEqual(ClientIdentity.defaultPlayerName(deviceName: "Living Room"),
                       "Living Room SpinViz")
    }

    func testRedundantAppleTVSuffixIsDropped() {
        XCTAssertEqual(ClientIdentity.defaultPlayerName(deviceName: "Alex's Apple TV"),
                       "Alex's SpinViz")
    }

    func testGenericPrivacyNameFallsBack() {
        // tvOS 16+ returns a generic name without the user-assigned-device-name
        // entitlement — that whole string must collapse to the fallback.
        XCTAssertEqual(ClientIdentity.defaultPlayerName(deviceName: "Apple TV"), "SpinViz Apple TV")
        XCTAssertEqual(ClientIdentity.defaultPlayerName(deviceName: "Apple TV 4K"), "SpinViz Apple TV")
    }

    func testNilAndEmptyFallBack() {
        XCTAssertEqual(ClientIdentity.defaultPlayerName(deviceName: nil), "SpinViz Apple TV")
        XCTAssertEqual(ClientIdentity.defaultPlayerName(deviceName: "   "), "SpinViz Apple TV")
    }
}
