// ABOUTME: HA camera_proxy request builders — URL + Bearer header, token never
// ABOUTME: appears in description / debugDescription. Also LocalAudioDuck + socket gate.

import XCTest

final class HaCameraProxyTests: XCTestCase {
    private let token = "tok-secret-never-log-me"
    private let base = URL(string: "http://ha:8123")!

    func testSnapshotRequestCarriesBearerAndEntityPath() {
        let req = HaCameraProxy.snapshotRequest(
            baseURL: base, token: token, entityId: "camera.front_door"
        )
        XCTAssertNotNil(req)
        XCTAssertEqual(req?.url.absoluteString, "http://ha:8123/api/camera_proxy/camera.front_door")
        XCTAssertEqual(req?.authorizationHeader, "Bearer \(token)")
        XCTAssertEqual(req?.accept, "image/jpeg")

        let urlReq = req!.urlRequest()
        XCTAssertEqual(urlReq.httpMethod, "GET")
        XCTAssertEqual(urlReq.value(forHTTPHeaderField: "Authorization"), "Bearer \(token)")
        XCTAssertEqual(urlReq.value(forHTTPHeaderField: "Accept"), "image/jpeg")
        XCTAssertEqual(
            HaCameraProxy.proxyURL(baseURL: base, entityId: "camera.front_door")?.absoluteString,
            "http://ha:8123/api/camera_proxy/camera.front_door"
        )
    }

    func testStreamRequestPrefersMultipartAccept() {
        let req = HaCameraProxy.streamRequest(
            baseURL: base, token: "tok", entityId: "camera.front_door"
        )
        XCTAssertNotNil(req)
        XCTAssertEqual(req?.url.absoluteString, "http://ha:8123/api/camera_proxy/camera.front_door")
        XCTAssertEqual(req?.authorizationHeader, "Bearer tok")
        XCTAssertTrue(req!.accept.contains("multipart/x-mixed-replace"))
    }

    func testDescriptionNeverContainsToken() {
        let req = HaCameraProxy.snapshotRequest(
            baseURL: base, token: token, entityId: "camera.front_door"
        )!
        XCTAssertFalse(req.description.contains(token), "description leaked the token")
        XCTAssertFalse(req.debugDescription.contains(token), "debugDescription leaked the token")
        XCTAssertFalse(String(describing: req).contains(token))
        XCTAssertFalse(String(reflecting: req).contains(token))
        XCTAssertTrue(req.description.contains("camera.front_door"))
        XCTAssertTrue(req.description.hasPrefix("GET "))
    }

    func testBlankEntityYieldsNil() {
        XCTAssertNil(HaCameraProxy.snapshotRequest(baseURL: base, token: token, entityId: "  "))
        XCTAssertNil(HaCameraProxy.streamRequest(baseURL: base, token: token, entityId: ""))
        XCTAssertNil(HaCameraProxy.proxyURL(baseURL: base, entityId: " "))
    }

    func testTrailingSlashOnBaseIsNormalized() {
        let slashed = URL(string: "http://ha:8123/")!
        let url = HaCameraProxy.proxyURL(baseURL: slashed, entityId: "camera.x")
        XCTAssertEqual(url?.absoluteString, "http://ha:8123/api/camera_proxy/camera.x")
    }
}

final class HaEventBusGateTests: XCTestCase {
    func testEnabledPlusTokenConnects() {
        XCTAssertTrue(HaEventBusGate.shouldConnect(featureEnabled: true, token: "abc"))
    }

    func testOffNeverConnectsEvenWithToken() {
        XCTAssertFalse(HaEventBusGate.shouldConnect(featureEnabled: false, token: "abc"))
    }

    func testOnWithoutTokenNeverConnects() {
        XCTAssertFalse(HaEventBusGate.shouldConnect(featureEnabled: true, token: ""))
        XCTAssertFalse(HaEventBusGate.shouldConnect(featureEnabled: true, token: "   "))
    }

    func testOffAndEmptyTokenNeverConnects() {
        XCTAssertFalse(HaEventBusGate.shouldConnect(featureEnabled: false, token: ""))
    }

    func testStartDoesNothingWhenDisabled() {
        // HaEventBus.start is wired exclusively through decideStart. Disabled
        // + token must refuse so no socket is opened (the old start() hard-coded
        // featureEnabled: true and made the gate tests give false confidence).
        let decision = HaEventBusGate.decideStart(
            featureEnabled: false,
            token: "dead-token-must-not-connect",
            running: false,
            sameEndpoint: false
        )
        XCTAssertEqual(decision, .refuse)
        XCTAssertFalse(
            HaEventBusGate.shouldConnect(featureEnabled: false, token: "dead-token-must-not-connect")
        )
    }

    func testStartRefusesDisabledEvenIfAlreadyRunning() {
        XCTAssertEqual(
            HaEventBusGate.decideStart(
                featureEnabled: false,
                token: "abc",
                running: true,
                sameEndpoint: true
            ),
            .refuse,
            "toggle OFF must tear down, not keep the socket"
        )
    }

    func testStartConnectsOnlyWhenEnabledAndTokenPresent() {
        XCTAssertEqual(
            HaEventBusGate.decideStart(
                featureEnabled: true,
                token: "abc",
                running: false,
                sameEndpoint: false
            ),
            .connect
        )
        XCTAssertEqual(
            HaEventBusGate.decideStart(
                featureEnabled: true,
                token: "abc",
                running: true,
                sameEndpoint: true
            ),
            .keep
        )
    }

    func testWebsocketURLMapsHttpAndHttps() {
        XCTAssertEqual(
            HaEventBusGate.websocketURL(from: URL(string: "http://ha:8123")!)?.absoluteString,
            "ws://ha:8123/api/websocket"
        )
        XCTAssertEqual(
            HaEventBusGate.websocketURL(from: URL(string: "https://ha.example.com/")!)?.absoluteString,
            "wss://ha.example.com/api/websocket"
        )
    }
}

/// Test-only recorder. Writes happen only from `LocalAudioDuckSerial`'s drain.
private final class AppliedBox: @unchecked Sendable {
    var values: [Float] = []
}

final class LocalAudioDuckTests: XCTestCase {
    func testEffectiveIsServerTimesDuck() {
        XCTAssertEqual(LocalAudioDuck.effectiveVolume(serverVolume: 1.0, duckFactor: 0.25), 0.25, accuracy: 0.0001)
        XCTAssertEqual(LocalAudioDuck.effectiveVolume(serverVolume: 0.80, duckFactor: 0.25), 0.20, accuracy: 0.0001)
        XCTAssertEqual(LocalAudioDuck.effectiveVolume(serverVolume: 0.50, duckFactor: 1.0), 0.50, accuracy: 0.0001)
    }

    func testRestoreExactlyWhenDuckIsOne() {
        XCTAssertEqual(LocalAudioDuck.effectiveVolume(serverVolume: 0.73, duckFactor: 1.0), 0.73, accuracy: 0.0001)
    }

    func testClampsOutOfRangeInputs() {
        XCTAssertEqual(LocalAudioDuck.effectiveVolume(serverVolume: 1.5, duckFactor: 0.25), 0.25, accuracy: 0.0001)
        XCTAssertEqual(LocalAudioDuck.effectiveVolume(serverVolume: -1, duckFactor: 0.25), 0, accuracy: 0.0001)
        XCTAssertEqual(LocalAudioDuck.effectiveVolume(serverVolume: 1, duckFactor: 2), 1, accuracy: 0.0001)
    }

    func testEchoDetection() {
        XCTAssertTrue(LocalAudioDuck.isEcho(inbound: 0.25, lastAppliedEffective: 0.25))
        XCTAssertTrue(LocalAudioDuck.isEcho(inbound: 0.252, lastAppliedEffective: 0.25))
        XCTAssertFalse(LocalAudioDuck.isEcho(inbound: 0.80, lastAppliedEffective: 0.25))
    }

    func testRestoreUsesExactPlayerVolumeNotProduct() {
        XCTAssertEqual(
            LocalAudioDuck.volumeToApply(serverVolume: 0.73, duckFactor: 1.0),
            0.73,
            accuracy: 0.00001
        )
        XCTAssertFalse(LocalAudioDuck.shouldApply(effective: 0.25, lastApplied: 0.25))
        XCTAssertTrue(LocalAudioDuck.shouldApply(effective: 0.25, lastApplied: nil))
    }

    func testRapidDuckThenClearEndsAtExactRestore() async {
        let serial = LocalAudioDuckSerial()
        let server: Float = 0.80
        // Applies are serialized by the actor, so this box is only written
        // from one apply at a time.
        let applied = AppliedBox()
        // Unstructured Tasks have no start-order guarantee, so gate the
        // clear request on the duck apply having actually begun; otherwise
        // the actor can legitimately serialize clear-then-duck and the
        // "ends at restore" assertion races (seen once on 2026-09-01).
        let duckApplyStarted = expectation(description: "duck apply started")
        let apply: @Sendable (Float) async -> Void = { volume in
            if volume < server { duckApplyStarted.fulfill() }
            try? await Task.sleep(for: .milliseconds(15))
            applied.values.append(volume)
        }

        let duck = Task { await serial.request(factor: 0.25, serverVolume: server, apply: apply) }
        await fulfillment(of: [duckApplyStarted], timeout: 2)
        let clear = Task { await serial.request(factor: 1.0, serverVolume: server, apply: apply) }
        _ = await duck.value
        _ = await clear.value

        let factor = await serial.requestedFactor
        XCTAssertEqual(factor, 1.0, accuracy: 0.0001)
        XCTAssertEqual(applied.values.last ?? -1, server, accuracy: 0.0001, "restore must set exactly playerVolumeLinear")
    }

    func testUnchangedEffectiveSkipsApply() async {
        let serial = LocalAudioDuckSerial()
        let box = AppliedBox()
        let apply: @Sendable (Float) async -> Void = { _ in box.values.append(1) }
        await serial.request(factor: 1.0, serverVolume: 0.5, apply: apply)
        await serial.request(factor: 1.0, serverVolume: 0.5, apply: apply)
        XCTAssertEqual(box.values.count, 1, "idempotent — skip setVolume when effective is unchanged")
    }
}
