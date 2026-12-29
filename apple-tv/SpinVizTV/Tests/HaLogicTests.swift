// ABOUTME: App-level logic tests for the Home Assistant side-channel — the pure JSON parsers
// ABOUTME: (states → players, get_queue → items) and this-device self-identification. These
// ABOUTME: cover the riskiest new Wave 3 logic without needing a live HA server or the sim.

import XCTest

final class HaLogicTests: XCTestCase {
    // MARK: - /api/states → players

    func testPlayersParsesMediaPlayersAndSkipsOthers() throws {
        let json = """
        [
          {"entity_id":"light.kitchen","state":"on","attributes":{"friendly_name":"Kitchen Light"}},
          {"entity_id":"media_player.office","state":"playing",
           "attributes":{"friendly_name":"Office","volume_level":0.4,"mass_player_type":"player",
             "group_members":["media_player.office","media_player.den"],
             "media_title":"Hey Ya","media_artist":"OutKast","media_album_name":"Speakerboxxx"}},
          {"entity_id":"media_player.no_name","state":"idle","attributes":{"friendly_name":""}}
        ]
        """.data(using: .utf8)!

        let players = try HaParsing.players(fromStatesJSON: json)
        XCTAssertEqual(players.count, 1, "only the named media_player should parse")
        let p = players[0]
        XCTAssertEqual(p.entityId, "media_player.office")
        XCTAssertEqual(p.slug, "office")
        XCTAssertEqual(p.friendlyName, "Office")
        XCTAssertEqual(p.volumePercent, 40)
        XCTAssertTrue(p.isMaManaged)
        XCTAssertEqual(p.groupMembers, ["media_player.office", "media_player.den"])
        XCTAssertEqual(p.mediaTitle, "Hey Ya")
        XCTAssertEqual(p.mediaArtist, "OutKast")
        XCTAssertTrue(p.isAvailable)
    }

    func testPlayersHandlesUnavailableAndMissingVolume() throws {
        let json = """
        [{"entity_id":"media_player.spinviz_tv","state":"unavailable",
          "attributes":{"friendly_name":"SpinViz TV","mass_player_type":"player"}}]
        """.data(using: .utf8)!
        let players = try HaParsing.players(fromStatesJSON: json)
        XCTAssertEqual(players.count, 1)
        XCTAssertFalse(players[0].isAvailable)
        XCTAssertEqual(players[0].volumePercent, 100, "absent volume_level defaults to full")
    }

    func testPlayersRejectsNonArray() {
        let json = "{\"not\":\"an array\"}".data(using: .utf8)!
        XCTAssertThrowsError(try HaParsing.players(fromStatesJSON: json))
    }

    // MARK: - get_queue → items

    func testQueueParsesServiceResponseKeyedByEntity() throws {
        let json = """
        {"service_response":{"media_player.office":{
          "current_index":1,
          "items":[
            {"queue_item_id":"a","media_item":{"name":"Track A","artist":"Artist A","album":"Album A"}},
            {"queue_item_id":"b","media_item":{"name":"Track B","artist":"Artist B"}},
            {"queue_item_id":"c","media_item":{"name":"Track C"}}
          ]}}}
        """.data(using: .utf8)!

        let items = try HaParsing.queue(fromServiceResponse: json, entityId: "media_player.office")
        XCTAssertEqual(items.count, 3)
        XCTAssertEqual(items[0].title, "Track A")
        XCTAssertEqual(items[0].artist, "Artist A")
        XCTAssertFalse(items[0].isCurrent)
        XCTAssertTrue(items[1].isCurrent, "current_index 1 flags the second item")
        XCTAssertNil(items[2].artist)
    }

    func testQueueParsesArtistsArrayAndCurrentItemId() throws {
        let json = """
        {"service_response":{
          "current_item":{"queue_item_id":"x2"},
          "elements":[
            {"queue_item_id":"x1","name":"One","artists":[{"name":"The Band"}]},
            {"queue_item_id":"x2","name":"Two","artists":["Solo"]}
          ]}}
        """.data(using: .utf8)!
        let items = try HaParsing.queue(fromServiceResponse: json, entityId: "media_player.any")
        XCTAssertEqual(items.count, 2)
        XCTAssertEqual(items[0].artist, "The Band")
        XCTAssertEqual(items[1].artist, "Solo")
        XCTAssertTrue(items[1].isCurrent, "current_item id matches x2")
    }

    func testQueueSynthesizesCurrentAndNextWhenItemsIsCount() throws {
        // The REAL live MA-over-HA-REST shape: `items` is an INT count, and the only
        // renderable tracks are current_item + next_item (verified against MA 2.9.9).
        let json = """
        {"service_response":{"media_player.kitchen":{
          "queue_id":"upa0","active":true,"name":"Kitchen",
          "items":22,"shuffle_enabled":false,"repeat_mode":"off",
          "current_index":3,"elapsed_time":163,
          "current_item":{"queue_item_id":"cur","media_item":{
            "media_type":"track","uri":"u://1","name":"Look What You Made Me Do",
            "artists":[{"name":"Taylor Swift"}],"album":{"name":"reputation"},"duration":211}},
          "next_item":{"queue_item_id":"nxt","media_item":{
            "media_type":"track","uri":"u://2","name":"Delicate",
            "artists":[{"name":"Taylor Swift"}],"album":{"name":"reputation"},"duration":232}}
        }}}
        """.data(using: .utf8)!

        let items = try HaParsing.queue(fromServiceResponse: json, entityId: "media_player.kitchen")
        XCTAssertEqual(items.count, 2, "current + next are synthesized, not an empty queue")
        XCTAssertEqual(items[0].title, "Look What You Made Me Do")
        XCTAssertEqual(items[0].artist, "Taylor Swift")
        XCTAssertEqual(items[0].album, "reputation", "album read from nested album.name")
        XCTAssertTrue(items[0].isCurrent, "current_item is flagged current")
        XCTAssertEqual(items[1].title, "Delicate")
        XCTAssertFalse(items[1].isCurrent)
    }

    func testQueueSynthesizesSingleItemWhenOnlyCurrent() throws {
        let json = """
        {"service_response":{"media_player.kitchen":{
          "name":"Kitchen","items":1,"current_index":0,
          "current_item":{"queue_item_id":"cur","media_item":{
            "name":"Solo Track","artists":[{"name":"Someone"}]}}
        }}}
        """.data(using: .utf8)!
        let items = try HaParsing.queue(fromServiceResponse: json, entityId: "media_player.kitchen")
        XCTAssertEqual(items.count, 1)
        XCTAssertEqual(items[0].title, "Solo Track")
        XCTAssertEqual(items[0].artist, "Someone")
        XCTAssertTrue(items[0].isCurrent)
    }

    // MARK: - Self-identification

    /// The real-world case: the live MA player is a suffixed dupe (`_4`) that's AVAILABLE while
    /// the canonical `spinviz_tv` is a stale `unavailable` leftover — we must pick the live one.
    func testSelfIDPrefersAvailableDupeOverUnavailableCanonical() {
        let players = [
            player("media_player.spinviz_tv", "SpinViz TV", state: "unavailable", ma: true),
            player("media_player.spinviz_tv_2", "SpinViz TV", state: "unavailable", ma: true),
            player("media_player.spinviz_tv_4", "SpinViz TV", state: "idle", ma: true),
            player("media_player.kitchen", "Kitchen", state: "playing", ma: true),
        ]
        XCTAssertEqual(HaSelfID.resolve(playerName: "SpinViz TV", among: players),
                       "media_player.spinviz_tv_4")
    }

    func testSelfIDPrefersCanonicalWhenAllAvailable() {
        let players = [
            player("media_player.spinviz_tv_2", "SpinViz TV", state: "idle", ma: true),
            player("media_player.spinviz_tv", "SpinViz TV", state: "idle", ma: true),
        ]
        XCTAssertEqual(HaSelfID.resolve(playerName: "SpinViz TV", among: players),
                       "media_player.spinviz_tv", "shortest slug wins among available")
    }

    func testSelfIDIgnoresNonMaManaged() {
        let players = [
            player("media_player.spinviz_tv", "SpinViz TV", state: "idle", ma: false),
        ]
        XCTAssertNil(HaSelfID.resolve(playerName: "SpinViz TV", among: players),
                     "non-MA entities are never a Sendspin self match")
    }

    func testSlugify() {
        XCTAssertEqual(HaSelfID.slugify("SpinViz TV"), "spinviz_tv")
        XCTAssertEqual(HaSelfID.slugify("Living-Room  Speaker"), "living_room_speaker")
    }

    // MARK: - HA URL normalization

    func testNormalizedHAURL() {
        XCTAssertEqual(ServerConfig.normalizedHAURL(from: "192.168.1.7")?.absoluteString,
                       "http://192.168.1.7:8123")
        XCTAssertEqual(ServerConfig.normalizedHAURL(from: "192.168.1.7:8123")?.absoluteString,
                       "http://192.168.1.7:8123")
        XCTAssertEqual(ServerConfig.normalizedHAURL(from: "https://ha.example.com")?.absoluteString,
                       "https://ha.example.com")
        XCTAssertNil(ServerConfig.normalizedHAURL(from: "   "))
    }

    // MARK: - Helper

    private func player(_ id: String, _ name: String, state: String, ma: Bool) -> HaPlayerState {
        HaPlayerState(entityId: id, slug: String(id.dropFirst("media_player.".count)),
                      friendlyName: name, state: state, volumeLevel: 0.5, groupMembers: [],
                      isMaManaged: ma, mediaTitle: nil, mediaArtist: nil, mediaAlbum: nil)
    }
}
