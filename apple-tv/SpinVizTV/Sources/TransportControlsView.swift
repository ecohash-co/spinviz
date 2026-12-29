// ABOUTME: The HUD transport block — track skip / play-pause on one row, group volume
// ABOUTME: on a second full-width row so the bar can never spill past the panel.

import SwiftUI

struct TransportControlsView: View {
    let model: ConnectionModel
    var focus: FocusState<ContentView.FocusTarget?>.Binding
    /// Demo Mode owns play/pause while active; HUD must not talk to MA then.
    var demoActive: Bool = false
    var demoPaused: Bool = false
    var onPlayPause: (() -> Void)? = nil

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(spacing: 18) {
                trackTransport
                Spacer(minLength: 12)
                if model.canSeek {
                    seekControls
                }
                if model.canShuffle || model.canRepeat {
                    shuffleRepeatControls
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)

            if model.canVolume {
                volumeRow
            }
        }
        .focusSection()
        .defaultFocus(focus, .playPause)
    }

    private var isTransportPlaying: Bool {
        demoActive ? !demoPaused : model.isPlaying
    }

    // MARK: - Track transport (music, not presets)

    private var trackTransport: some View {
        HStack(spacing: 12) {
            if model.canPrevious {
                Button {
                    Task { await model.previousTrack() }
                } label: {
                    Image(systemName: "backward.end.fill")
                        .font(.title3.weight(.semibold))
                }
                .buttonStyle(HUDButtonStyle())
                .focused(focus, equals: .trackPrev)
                .accessibilityLabel("Previous track")
            }

            Button {
                if let onPlayPause {
                    onPlayPause()
                } else {
                    Task { await model.togglePlayPause() }
                }
            } label: {
                ZStack {
                    Image(systemName: isTransportPlaying ? "pause.fill" : "play.fill")
                        .font(.title2.weight(.bold))
                        .opacity(model.isTransportPending && !demoActive ? 0.35 : 1)
                    if model.isTransportPending && !demoActive {
                        ProgressView()
                    }
                }
                .frame(minWidth: 28)
            }
            .buttonStyle(HUDButtonStyle())
            .focused(focus, equals: .playPause)
            .disabled(!(demoActive || model.canPlayPause))
            .accessibilityLabel(isTransportPlaying ? "Pause" : "Play")

            if model.canNext {
                Button {
                    Task { await model.nextTrack() }
                } label: {
                    Image(systemName: "forward.end.fill")
                        .font(.title3.weight(.semibold))
                }
                .buttonStyle(HUDButtonStyle())
                .focused(focus, equals: .trackNext)
                .accessibilityLabel("Next track")
            }
        }
    }

    private var shuffleRepeatControls: some View {
        HStack(spacing: 12) {
            if model.canShuffle {
                Button {
                    Task { await model.toggleShuffle() }
                } label: {
                    Image(systemName: "shuffle")
                        .font(.title3.weight(.semibold))
                        .foregroundStyle(model.shuffleEnabled ? HUDTheme.accent : Color.white)
                }
                .buttonStyle(HUDButtonStyle())
                .focused(focus, equals: .shuffle)
                .accessibilityLabel(model.shuffleEnabled ? "Shuffle on" : "Shuffle off")
            }

            if model.canRepeat {
                Button {
                    Task { await model.cycleRepeat() }
                } label: {
                    Image(systemName: model.repeatSystemImage)
                        .font(.title3.weight(.semibold))
                        .foregroundStyle(model.repeatIsActive ? HUDTheme.accent : Color.white)
                }
                .buttonStyle(HUDButtonStyle())
                .focused(focus, equals: .repeatMode)
                .accessibilityLabel("Repeat mode")
            }
        }
    }

    private var seekControls: some View {
        HStack(spacing: 12) {
            Button {
                Task { await model.seekBy(-15) }
            } label: {
                Image(systemName: "gobackward.15")
                    .font(.title3.weight(.semibold))
            }
            .buttonStyle(HUDButtonStyle())
            .focused(focus, equals: .seekBack)
            .accessibilityLabel("Skip back 15 seconds")

            Button {
                Task { await model.seekBy(15) }
            } label: {
                Image(systemName: "goforward.15")
                    .font(.title3.weight(.semibold))
            }
            .buttonStyle(HUDButtonStyle())
            .focused(focus, equals: .seekForward)
            .accessibilityLabel("Skip forward 15 seconds")
        }
    }

    // MARK: - Group volume (own row — the bar fills leftover width, never the card)

    private var volumeRow: some View {
        HStack(spacing: 14) {
            Button {
                Task { await model.adjustGroupVolume(-5) }
            } label: {
                Image(systemName: "speaker.wave.1.fill")
                    .font(.body.weight(.semibold))
            }
            .buttonStyle(HUDButtonStyle())
            .focused(focus, equals: .volDown)
            .accessibilityLabel("Volume down")

            volumeBar

            Text("\(model.groupVolume)")
                .font(.body.monospacedDigit().weight(.semibold))
                .foregroundStyle(.white.opacity(model.groupMuted ? 0.4 : 0.9))
                .lineLimit(1)
                .fixedSize()
                .frame(minWidth: 44, alignment: .trailing)

            Button {
                Task { await model.adjustGroupVolume(5) }
            } label: {
                Image(systemName: "speaker.wave.3.fill")
                    .font(.body.weight(.semibold))
            }
            .buttonStyle(HUDButtonStyle())
            .focused(focus, equals: .volUp)
            .accessibilityLabel("Volume up")
        }
        .frame(maxWidth: .infinity)
        .padding(.horizontal, 4)
        .padding(.vertical, 6)
        .background(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .fill(.white.opacity(0.05))
        )
    }

    private var volumeBar: some View {
        GeometryReader { geo in
            ZStack(alignment: .leading) {
                Capsule().fill(.white.opacity(0.14))
                Capsule()
                    .fill(model.groupMuted ? .white.opacity(0.28) : HUDTheme.accent)
                    .frame(width: max(6, geo.size.width * CGFloat(model.groupVolume) / 100))
            }
        }
        .frame(height: 8)
        .frame(maxWidth: .infinity)
        .accessibilityLabel("Volume \(model.groupVolume) percent")
    }
}
