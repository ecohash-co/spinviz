// ABOUTME: The SpeakerGroupBackend / QueueBackend contract (mirrors the Android TV Wave 3
// ABOUTME: backend so the two platforms stay conceptually aligned) + its Home-Assistant
// ABOUTME: implementation, plus the @Observable SpeakersModel the focus UI binds to.
//
// Group join/unjoin/volume and the play queue are HA-mediated because they are not
// expressible in Sendspin v1 (see docs/sendspin-cross-platform-plan.md §6). The backend
// protocols isolate that fact: if MA ever grows native group/queue commands, only the
// backend impl changes, not the UI.

import Foundation
import Observation

// MARK: - Contract (shared shape with Android TV Wave 3)

/// Whole-speaker-group management over a side-channel (HA today).
protocol SpeakerGroupBackend: Sendable {
    /// All media_player entities (self + others), unfiltered — the model decides what to show.
    func players() async throws -> [HaPlayerState]
    /// The entity_ids currently grouped with `entityId` (from `/api/states`).
    func groupMembers(of entityId: String) async throws -> [String]
    /// Add `members` to `target`'s sync group (HA media_player.join).
    func join(target: String, members: [String]) async throws
    /// Remove `entityId` from its group (HA media_player.unjoin).
    func unjoin(_ entityId: String) async throws
    /// Set a player's volume, 0…100 (HA media_player.volume_set expects 0…1).
    func setGroupVolume(_ entityId: String, percent: Int) async throws
    /// Resolve THIS device's Sendspin player to its HA entity_id (nil if not found yet).
    func resolveSelf(playerName: String) async throws -> String?
}

/// Read-only view of the active play queue over a side-channel (HA/MA today).
protocol QueueBackend: Sendable {
    func getQueue(entityId: String) async throws -> [HaQueueItem]
}

// MARK: - Home Assistant implementation

/// Backs both contracts with `HaClient`. Stateless beyond the client; safe to recreate when
/// Settings change. Not configured → throws `HaError.notConfigured` so callers can no-op.
struct HaMediatedBackend: SpeakerGroupBackend, QueueBackend {
    let client: HaClient

    /// Build from ServerConfig; nil when HA isn't fully configured (feature off).
    init?() {
        guard let c = HaClient(fromConfig: ()) else { return nil }
        self.client = c
    }

    init(client: HaClient) { self.client = client }

    func players() async throws -> [HaPlayerState] {
        try await client.fetchPlayers()
    }

    func groupMembers(of entityId: String) async throws -> [String] {
        let all = try await client.fetchPlayers()
        return all.first { $0.entityId == entityId }?.groupMembers ?? []
    }

    func join(target: String, members: [String]) async throws {
        try await client.callService(
            domain: "media_player", service: "join",
            data: ["entity_id": target, "group_members": members]
        )
    }

    func unjoin(_ entityId: String) async throws {
        try await client.callService(
            domain: "media_player", service: "unjoin",
            data: ["entity_id": entityId]
        )
    }

    func setGroupVolume(_ entityId: String, percent: Int) async throws {
        let level = Double(min(100, max(0, percent))) / 100.0
        try await client.callService(
            domain: "media_player", service: "volume_set",
            data: ["entity_id": entityId, "volume_level": level]
        )
    }

    func resolveSelf(playerName: String) async throws -> String? {
        let all = try await client.fetchPlayers()
        return HaSelfID.resolve(playerName: playerName, among: all)
    }

    func getQueue(entityId: String) async throws -> [HaQueueItem] {
        try await client.fetchQueue(entityId: entityId)
    }
}

// MARK: - Observable model for the focus UI

/// Owns the HA side-channel state for the Speakers + Queue panels: the player list, this
/// device's resolved entity_id, the queue, and in-flight/error status. A pure UI adjunct —
/// ConnectionModel (the Sendspin correctness surface) is untouched.
///
/// Mirrors the companion app's SendspinManager multiroom half: optimistic membership/volume updates,
/// reconciled by the next `refresh()` from HA's authoritative `/api/states`.
@MainActor
@Observable
final class SpeakersModel {
    /// The Sendspin player name this device registers as — used for self-identification.
    /// MUST match what ConnectionModel advertises in the hello, which is
    /// `ClientIdentity.effectivePlayerName()` (custom name, else device-derived) —
    /// a hardcoded literal here silently broke This-TV/queue/group for every user
    /// with a real player name (pre-release audit 2026-08-16).
    static var selfPlayerName: String { ClientIdentity.effectivePlayerName() }

    private(set) var players: [HaPlayerState] = []
    private(set) var selfEntityId: String?
    private(set) var queue: [HaQueueItem] = []

    private(set) var isRefreshing = false
    private(set) var isLoadingQueue = false
    /// Last user-facing error (nil when healthy). `.notConfigured` is surfaced as guidance,
    /// not an error banner, by the views.
    private(set) var lastError: HaError?

    /// True when HA is enabled + fully configured. The panels show a setup hint otherwise.
    var isConfigured: Bool { ServerConfig.haConfigured }

    private var backend: HaMediatedBackend? { HaMediatedBackend() }

    // MARK: Derived views for the UI

    /// Players to list: MA-managed only (hide Chromecast/AppleTV clutter), self first, then
    /// name-sorted. If self somehow isn't MA-managed we still include it.
    var listedPlayers: [HaPlayerState] {
        players
            .filter { $0.isMaManaged || $0.entityId == selfEntityId }
            .sorted { a, b in
                if (a.entityId == selfEntityId) != (b.entityId == selfEntityId) {
                    return a.entityId == selfEntityId
                }
                return a.friendlyName.localizedCaseInsensitiveCompare(b.friendlyName) == .orderedAscending
            }
    }

    /// This device's HA state, if resolved.
    var selfPlayer: HaPlayerState? {
        guard let id = selfEntityId else { return nil }
        return players.first { $0.entityId == id }
    }

    /// The entity_ids currently grouped with this device (its group_members, plus itself).
    var selfGroupMembers: Set<String> {
        guard let me = selfPlayer else { return [] }
        return Set(me.groupMembers).union([me.entityId])
    }

    /// True when `entity` is in the same group as this device.
    func isGrouped(_ entity: HaPlayerState) -> Bool {
        selfGroupMembers.contains(entity.entityId)
    }

    // MARK: Refresh

    /// Pull the authoritative player list + resolve self. Cheap; call on panel open and after
    /// each mutation. No-op (clears state) when HA isn't configured.
    func refresh() async {
        guard let backend else {
            players = []; selfEntityId = nil
            lastError = isConfigured ? .notConfigured : nil
            return
        }
        isRefreshing = true
        defer { isRefreshing = false }
        do {
            let all = try await backend.players()
            players = all
            selfEntityId = HaSelfID.resolve(playerName: Self.selfPlayerName, among: all)
            lastError = nil
            RemoteLog.shared.log(
                "HA refresh — players=\(all.count) self=\(selfEntityId ?? "unresolved")",
                level: "info", category: "ha"
            )
        } catch let e as HaError {
            lastError = e
            RemoteLog.shared.log("HA refresh failed — \(e)", level: "warn", category: "ha")
        } catch {
            lastError = .transport(error.localizedDescription)
            RemoteLog.shared.log("HA refresh failed — \(error.localizedDescription)", level: "warn", category: "ha")
        }
    }

    // MARK: Group mutations (optimistic, reconciled by refresh)

    /// Add `entity` to this device's group. If this device isn't in any group yet the join
    /// forms a new one anchored on self.
    func addToGroup(_ entity: HaPlayerState) async {
        guard let backend, let me = selfEntityId else {
            RemoteLog.shared.log("HA addToGroup — self entity not resolved; refreshing", level: "warn", category: "ha")
            await refresh(); return
        }
        optimisticallySetMembership(entity.entityId, grouped: true)
        do {
            try await backend.join(target: me, members: [entity.entityId])
            RemoteLog.shared.log("HA join — \(entity.entityId) -> \(me)", level: "info", category: "ha")
        } catch {
            RemoteLog.shared.log("HA join failed — \(error)", level: "warn", category: "ha")
        }
        await refresh()
    }

    /// Remove `entity` from its group.
    func removeFromGroup(_ entity: HaPlayerState) async {
        guard let backend else { return }
        optimisticallySetMembership(entity.entityId, grouped: false)
        do {
            try await backend.unjoin(entity.entityId)
            RemoteLog.shared.log("HA unjoin — \(entity.entityId)", level: "info", category: "ha")
        } catch {
            RemoteLog.shared.log("HA unjoin failed — \(error)", level: "warn", category: "ha")
        }
        await refresh()
    }

    /// Toggle `entity`'s membership in this device's group. Removing self ungroups this device.
    func toggleMembership(_ entity: HaPlayerState) async {
        if isGrouped(entity) {
            await removeFromGroup(entity)
        } else {
            await addToGroup(entity)
        }
    }

    /// Set a player's volume (0…100), optimistically reflected then reconciled.
    func setVolume(_ entity: HaPlayerState, percent: Int) async {
        guard let backend else { return }
        let clamped = min(100, max(0, percent))
        optimisticallySetVolume(entity.entityId, percent: clamped)
        do {
            try await backend.setGroupVolume(entity.entityId, percent: clamped)
            RemoteLog.shared.log("HA volume_set — \(entity.entityId)=\(clamped)", level: "info", category: "ha")
        } catch {
            RemoteLog.shared.log("HA volume_set failed — \(error)", level: "warn", category: "ha")
        }
        await refresh()
    }

    // MARK: Queue

    /// Load the active queue for this device's group (falls back to self's entity).
    func loadQueue() async {
        guard let backend, let me = selfEntityId else {
            queue = []
            lastError = isConfigured && selfEntityId == nil ? nil : lastError
            return
        }
        isLoadingQueue = true
        defer { isLoadingQueue = false }
        do {
            queue = try await backend.getQueue(entityId: me)
            RemoteLog.shared.log("HA get_queue — \(queue.count) items for \(me)", level: "info", category: "ha")
        } catch let e as HaError {
            lastError = e
            RemoteLog.shared.log("HA get_queue failed — \(e)", level: "warn", category: "ha")
        } catch {
            lastError = .transport(error.localizedDescription)
            RemoteLog.shared.log("HA get_queue failed — \(error.localizedDescription)", level: "warn", category: "ha")
        }
    }

    // MARK: Optimistic helpers

    private func optimisticallySetMembership(_ entityId: String, grouped: Bool) {
        guard let selfId = selfEntityId,
              let idx = players.firstIndex(where: { $0.entityId == selfId }) else { return }
        var me = players[idx]
        var members = Set(me.groupMembers)
        if grouped { members.insert(entityId) } else { members.remove(entityId) }
        me = HaPlayerState(
            entityId: me.entityId, slug: me.slug, friendlyName: me.friendlyName, state: me.state,
            volumeLevel: me.volumeLevel, groupMembers: Array(members), isMaManaged: me.isMaManaged,
            mediaTitle: me.mediaTitle, mediaArtist: me.mediaArtist, mediaAlbum: me.mediaAlbum
        )
        players[idx] = me
    }

    private func optimisticallySetVolume(_ entityId: String, percent: Int) {
        guard let idx = players.firstIndex(where: { $0.entityId == entityId }) else { return }
        let p = players[idx]
        players[idx] = HaPlayerState(
            entityId: p.entityId, slug: p.slug, friendlyName: p.friendlyName, state: p.state,
            volumeLevel: Double(percent) / 100.0, groupMembers: p.groupMembers, isMaManaged: p.isMaManaged,
            mediaTitle: p.mediaTitle, mediaArtist: p.mediaArtist, mediaAlbum: p.mediaAlbum
        )
    }
}
