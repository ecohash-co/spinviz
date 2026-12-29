// ABOUTME: Fixture tests for DoorbellEventFilter — rising edge, wrong entity,
// ABOUTME: repeated 'on', malformed payload. Ports Android DoorbellEventFilterTest.

import XCTest

final class DoorbellEventFilterTests: XCTestCase {
    private let watched: Set<String> = [
        "binary_sensor.front_door_ding",
        "binary_sensor.side_door",
        "camera.front_door",
    ]

    func testStateChangedRisingEdgeOnWatchedEntityMatches() {
        let json = """
        {
          "type": "event",
          "event": {
            "event_type": "state_changed",
            "data": {
              "entity_id": "binary_sensor.front_door_ding",
              "old_state": {"entity_id":"binary_sensor.front_door_ding","state":"off"},
              "new_state": {"entity_id":"binary_sensor.front_door_ding","state":"on"}
            }
          }
        }
        """
        let e = DoorbellEventFilter.match(messageJSON: json, watchedEntities: watched)
        XCTAssertNotNil(e)
        XCTAssertEqual(e?.entityId, "binary_sensor.front_door_ding")
        XCTAssertEqual(e?.newState, "on")
        XCTAssertEqual(e?.source, .stateChanged)
    }

    func testStateChangedDetectedStateMatches() {
        let json = """
        {
          "type": "event",
          "event": {
            "event_type": "state_changed",
            "data": {
              "entity_id": "binary_sensor.side_door",
              "old_state": {"state":"off"},
              "new_state": {"state":"detected"}
            }
          }
        }
        """
        let e = DoorbellEventFilter.match(messageJSON: json, watchedEntities: watched)
        XCTAssertNotNil(e)
        XCTAssertEqual(e?.entityId, "binary_sensor.side_door")
    }

    func testUnwatchedEntityIgnored() {
        let json = """
        {
          "type": "event",
          "event": {
            "event_type": "state_changed",
            "data": {
              "entity_id": "binary_sensor.garage",
              "old_state": {"state":"off"},
              "new_state": {"state":"on"}
            }
          }
        }
        """
        XCTAssertNil(DoorbellEventFilter.match(messageJSON: json, watchedEntities: watched))
    }

    func testFeatureOffEmptyWatchSetIgnoresAll() {
        let json = """
        {
          "type": "event",
          "event": {
            "event_type": "state_changed",
            "data": {
              "entity_id": "binary_sensor.front_door_ding",
              "old_state": {"state":"off"},
              "new_state": {"state":"on"}
            }
          }
        }
        """
        XCTAssertNil(DoorbellEventFilter.match(messageJSON: json, watchedEntities: []))
    }

    func testStillOnRefreshIgnoredNoRisingEdge() {
        let json = """
        {
          "type": "event",
          "event": {
            "event_type": "state_changed",
            "data": {
              "entity_id": "binary_sensor.front_door_ding",
              "old_state": {"state":"on"},
              "new_state": {"state":"on"}
            }
          }
        }
        """
        XCTAssertNil(DoorbellEventFilter.match(messageJSON: json, watchedEntities: watched))
    }

    func testRepeatedOnAfterDetectedIgnored() {
        let json = """
        {
          "type": "event",
          "event": {
            "event_type": "state_changed",
            "data": {
              "entity_id": "binary_sensor.front_door_ding",
              "old_state": {"state":"detected"},
              "new_state": {"state":"on"}
            }
          }
        }
        """
        XCTAssertNil(DoorbellEventFilter.match(messageJSON: json, watchedEntities: watched))
    }

    func testOffTransitionIgnored() {
        let json = """
        {
          "type": "event",
          "event": {
            "event_type": "state_changed",
            "data": {
              "entity_id": "binary_sensor.front_door_ding",
              "old_state": {"state":"on"},
              "new_state": {"state":"off"}
            }
          }
        }
        """
        XCTAssertNil(DoorbellEventFilter.match(messageJSON: json, watchedEntities: watched))
    }

    func testEntityIdCaseInsensitive() {
        let json = """
        {
          "type": "event",
          "event": {
            "event_type": "state_changed",
            "data": {
              "entity_id": "Binary_Sensor.Front_Door_Ding",
              "old_state": {"state":"off"},
              "new_state": {"state":"on"}
            }
          }
        }
        """
        XCTAssertNotNil(DoorbellEventFilter.match(messageJSON: json, watchedEntities: watched))
    }

    func testFrigateNewEventWithCameraMatches() {
        let json = """
        {
          "type": "event",
          "event": {
            "event_type": "frigate/events",
            "data": {
              "type": "new",
              "after": {"camera": "front_door", "label": "person"}
            }
          }
        }
        """
        let e = DoorbellEventFilter.match(messageJSON: json, watchedEntities: watched)
        XCTAssertNotNil(e)
        XCTAssertEqual(e?.source, .frigate)
        XCTAssertEqual(e?.cameraEntityHint, "camera.front_door")
    }

    func testFrigateEndIgnored() {
        let json = """
        {
          "type": "event",
          "event": {
            "event_type": "frigate/events",
            "data": {
              "type": "end",
              "after": {"camera": "front_door"}
            }
          }
        }
        """
        XCTAssertNil(DoorbellEventFilter.match(messageJSON: json, watchedEntities: watched))
    }

    func testMalformedJsonReturnsNil() {
        XCTAssertNil(DoorbellEventFilter.match(messageJSON: "{not json", watchedEntities: watched))
        XCTAssertNil(DoorbellEventFilter.match(messageJSON: "", watchedEntities: watched))
        XCTAssertNil(DoorbellEventFilter.match(messageJSON: "null", watchedEntities: watched))
        XCTAssertNil(DoorbellEventFilter.match(messageJSON: "[]", watchedEntities: watched))
    }

    func testInnerEventObjectWithoutEnvelopeWorks() {
        let json = """
        {
          "event_type": "state_changed",
          "data": {
            "entity_id": "binary_sensor.front_door_ding",
            "old_state": {"state":"off"},
            "new_state": {"state":"on"}
          }
        }
        """
        XCTAssertNotNil(DoorbellEventFilter.match(messageJSON: json, watchedEntities: watched))
    }

    func testMissingNewStateIsIgnored() {
        let json = """
        {
          "event_type": "state_changed",
          "data": {
            "entity_id": "binary_sensor.front_door_ding",
            "old_state": {"state":"off"}
          }
        }
        """
        XCTAssertNil(DoorbellEventFilter.match(messageJSON: json, watchedEntities: watched))
    }
}
