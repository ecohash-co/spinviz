// ABOUTME: The play-queue focus panel — shows the active Music Assistant queue with the
// ABOUTME: current track highlighted. Read-only (Sendspin v1 can't reorder); HA-mediated.
//
// The queue isn't expressible in Sendspin v1, so this reads it via music_assistant.get_queue
// through SpeakersModel/HaClient. Presented as a sheet; same card aesthetic as the HUD.

import SwiftUI

struct QueueView: View {
    let speakers: SpeakersModel
    /// Not-configured shortcut: ContentView dismisses this sheet, then presents Settings
    /// (sheet-on-sheet is unreliable on tvOS, so the chaining lives in the presenter).
    var openSettings: (() -> Void)? = nil
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 32) {
                header
                if !speakers.isConfigured {
                    notConfiguredCard
                } else if speakers.queue.isEmpty {
                    emptyCard
                } else {
                    ForEach(Array(speakers.queue.enumerated()), id: \.element.id) { index, item in
                        QueueRow(item: item, index: index)
                    }
                }
                Button("Done") { dismiss() }
                    .font(.title3)
                    .padding(.top, 8)
            }
            .padding(80)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        // Resolve self first (queue is keyed on this device's entity), then load the queue.
        .task {
            if speakers.selfEntityId == nil { await speakers.refresh() }
            await speakers.loadQueue()
        }
    }

    private var header: some View {
        HStack(spacing: 20) {
            // MA-over-HA-REST exposes only current + next (not the full list),
            // so this is an "Up Next" preview rather than the whole queue.
            Text("Up Next")
                .font(.system(size: 56, weight: .bold, design: .rounded))
                .foregroundStyle(.white)
            if speakers.isLoadingQueue { ProgressView().scaleEffect(1.2) }
            Spacer()
            Button {
                Task { await speakers.loadQueue() }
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
            Text("The play queue is read from your Music Assistant server via Home Assistant. Configure it in Settings → Home Assistant.")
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
                Text("The queue is empty.")
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(.white.opacity(0.8))
            }
        }
        .cardBackground()
    }
}

private struct QueueRow: View {
    let item: HaQueueItem
    let index: Int
    // Rows are focusable (read-only, no action) so the D-pad can walk/scroll the list;
    // the focused row brightens so position is unmistakable at 10 ft.
    @FocusState private var focused: Bool

    var body: some View {
        HStack(spacing: 24) {
            Group {
                if item.isCurrent {
                    Image(systemName: "speaker.wave.2.fill").foregroundStyle(.green)
                } else {
                    Text("\(index + 1)").foregroundStyle(.white.opacity(0.4))
                }
            }
            .font(.title3.weight(.bold).monospacedDigit())
            .frame(width: 60, alignment: .center)

            VStack(alignment: .leading, spacing: 4) {
                Text(item.title)
                    .font(.title3.weight(item.isCurrent ? .bold : .medium))
                    .foregroundStyle(item.isCurrent ? .white : .white.opacity(0.85))
                    .lineLimit(1)
                if let subtitle = subtitle {
                    Text(subtitle)
                        .font(.callout)
                        .foregroundStyle(.white.opacity(0.5))
                        .lineLimit(1)
                }
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 28)
        .padding(.vertical, 18)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .fill(.white.opacity(focused ? 0.22 : (item.isCurrent ? 0.12 : 0)))
        )
        .overlay(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .stroke(.white.opacity(focused ? 0.45 : 0), lineWidth: 2)
        )
        .scaleEffect(focused ? 1.02 : 1)
        .animation(.easeOut(duration: 0.15), value: focused)
        .focusable(true)
        .focused($focused)
    }

    private var subtitle: String? {
        switch (item.artist, item.album) {
        case let (artist?, album?): return "\(artist) · \(album)"
        case let (artist?, nil): return artist
        case let (nil, album?): return album
        default: return nil
        }
    }
}
