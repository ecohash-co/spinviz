// ABOUTME: The Speakers / multiroom-group focus panel — lists Music Assistant players
// ABOUTME: (grouped / ungrouped, this device highlighted), lets the user add/remove speakers
// ABOUTME: to/from this TV's sync group, and adjust each player's volume. HA-mediated (Wave 3).
//
// Group membership isn't expressible in Sendspin v1, so this drives Home Assistant's
// media_player.join/unjoin/volume_set through SpeakersModel. Presented as a sheet so tvOS
// handles focus for us; the same card aesthetic as the HUD / Settings.

import SwiftUI

struct SpeakersView: View {
    let speakers: SpeakersModel
    /// Not-configured shortcut: ContentView dismisses this sheet, then presents Settings
    /// (sheet-on-sheet is unreliable on tvOS, so the chaining lives in the presenter).
    var openSettings: (() -> Void)? = nil
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 40) {
                header
                if !speakers.isConfigured {
                    notConfiguredCard
                } else if speakers.listedPlayers.isEmpty {
                    emptyCard
                } else {
                    ForEach(speakers.listedPlayers) { player in
                        SpeakerRow(player: player, speakers: speakers)
                    }
                }
                Button("Done") { dismiss() }
                    .font(.title3)
                    .padding(.top, 8)
            }
            .padding(80)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .task { await speakers.refresh() }
    }

    private var header: some View {
        HStack(spacing: 20) {
            Text("Speakers")
                .font(.system(size: 56, weight: .bold, design: .rounded))
                .foregroundStyle(.white)
            if speakers.isRefreshing { ProgressView().scaleEffect(1.2) }
            Spacer()
            Button {
                Task { await speakers.refresh() }
            } label: {
                Label("Refresh", systemImage: "arrow.clockwise")
                    .font(.title3.weight(.semibold))
            }
        }
    }

    private var notConfiguredCard: some View {
        VStack(alignment: .leading, spacing: 14) {
            Label("Home Assistant not configured", systemImage: "exclamationmark.triangle")
                .font(.title2.weight(.semibold))
                .foregroundStyle(.yellow)
            Text("Speaker grouping and the queue use your Home Assistant server. Add its address and a long-lived token in Settings → Home Assistant, then enable it.")
                .font(.title3)
                .foregroundStyle(.white.opacity(0.7))
                .fixedSize(horizontal: false, vertical: true)
            if let openSettings {
                Button {
                    openSettings()
                } label: {
                    Label("Open Settings", systemImage: "gearshape.fill")
                        .font(.title3.weight(.semibold))
                }
                .padding(.top, 6)
            }
        }
        .cardBackground()
    }

    private var emptyCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            if let err = speakers.lastError, err != .notConfigured {
                Label("\(err)", systemImage: "wifi.exclamationmark")
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(.red)
            } else {
                Text("No Music Assistant players found.")
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(.white.opacity(0.8))
            }
        }
        .cardBackground()
    }
}

/// One player row: name + status, a group toggle, and ± volume. This device is highlighted.
private struct SpeakerRow: View {
    let player: HaPlayerState
    let speakers: SpeakersModel

    private var isSelf: Bool { player.entityId == speakers.selfEntityId }
    private var grouped: Bool { speakers.isGrouped(player) }

    var body: some View {
        HStack(spacing: 28) {
            VStack(alignment: .leading, spacing: 6) {
                HStack(spacing: 12) {
                    Text(player.friendlyName)
                        .font(.title2.weight(.semibold))
                        .foregroundStyle(.white)
                        .lineLimit(1)
                    if isSelf {
                        Text("This TV")
                            .font(.caption.weight(.bold))
                            .foregroundStyle(.black)
                            .padding(.horizontal, 10).padding(.vertical, 4)
                            .background(Capsule().fill(.white.opacity(0.9)))
                    }
                    if grouped {
                        Image(systemName: "link")
                            .font(.callout.weight(.bold))
                            .foregroundStyle(.green)
                    }
                }
                Text(statusLine)
                    .font(.callout)
                    .foregroundStyle(.white.opacity(0.55))
                    .lineLimit(1)
            }

            Spacer(minLength: 20)

            // Volume ±
            HStack(spacing: 14) {
                Button {
                    Task { await speakers.setVolume(player, percent: player.volumePercent - 5) }
                } label: { Image(systemName: "speaker.wave.1").font(.title3.weight(.bold)).frame(minWidth: 44) }
                Text("\(player.volumePercent)%")
                    .font(.title3.monospacedDigit())
                    .foregroundStyle(.white.opacity(0.8))
                    .frame(width: 90)
                Button {
                    Task { await speakers.setVolume(player, percent: player.volumePercent + 5) }
                } label: { Image(systemName: "speaker.wave.3").font(.title3.weight(.bold)).frame(minWidth: 44) }
            }

            // Group / ungroup (self can't group with itself — hide its toggle when it's the anchor)
            if !isSelf {
                Button {
                    Task { await speakers.toggleMembership(player) }
                } label: {
                    Label(grouped ? "Remove" : "Add",
                          systemImage: grouped ? "minus.circle" : "plus.circle")
                        .font(.title3.weight(.semibold))
                        .frame(minWidth: 200)
                }
            } else if grouped {
                Button {
                    Task { await speakers.removeFromGroup(player) }
                } label: {
                    Label("Ungroup", systemImage: "rectangle.on.rectangle.slash")
                        .font(.title3.weight(.semibold))
                        .frame(minWidth: 200)
                }
            }
        }
        .padding(28)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(
            RoundedRectangle(cornerRadius: 20, style: .continuous)
                .fill(.white.opacity(isSelf ? 0.12 : 0.06))
                .overlay(
                    RoundedRectangle(cornerRadius: 20, style: .continuous)
                        .stroke(.white.opacity(isSelf ? 0.22 : 0.10), lineWidth: 1)
                )
        )
    }

    private var statusLine: String {
        var parts: [String] = [player.state.capitalized]
        if let t = player.mediaTitle, !t.isEmpty {
            parts.append(player.mediaArtist.map { "\(t) — \($0)" } ?? t)
        }
        return parts.joined(separator: " · ")
    }
}

extension View {
    /// Consistent rounded translucent card used across the Speakers/Queue panels.
    /// (Mirrors SettingsView's private `cardBackground`; kept internal so both panels share it.)
    func cardBackground() -> some View {
        self
            .padding(36)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(
                RoundedRectangle(cornerRadius: 24, style: .continuous)
                    .fill(.white.opacity(0.06))
                    .overlay(
                        RoundedRectangle(cornerRadius: 24, style: .continuous)
                            .stroke(.white.opacity(0.10), lineWidth: 1)
                    )
            )
    }
}
