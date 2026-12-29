// ABOUTME: rustFrame-aware quick menu for Art & Photos mode — channel cycle,
// ABOUTME: display-mode toggle, host URL, Settings shortcut (Android PhotosMenuOverlay parity).

import SwiftUI

struct PhotosMenuView: View {
    @Binding var channelID: String
    @Binding var displayModeRaw: String
    let hostURL: String
    let openSettings: () -> Void

    @State private var channels: [RustFrameClient.Channel] = []
    @State private var loading = true
    @State private var error: String?

    var body: some View {
        NavigationStack {
            List {
                Section {
                    if loading {
                        Text("Loading channels…")
                            .foregroundStyle(.secondary)
                    } else if let error {
                        Text(error)
                            .foregroundStyle(.secondary)
                        Button("Retry") { Task { await loadChannels() } }
                    } else if channels.isEmpty {
                        Text("No channels")
                            .foregroundStyle(.secondary)
                    } else {
                        Picker("Channel", selection: $channelID) {
                            ForEach(channels, id: \.id) { ch in
                                Text(ch.name).tag(ch.id)
                            }
                        }
                        .pickerStyle(.navigationLink)
                    }
                } header: {
                    Text("Channel")
                } footer: {
                    Text("Swipe or Select to change the rustFrame channel.")
                }

                Section("Display mode") {
                    Picker("Display mode", selection: $displayModeRaw) {
                        ForEach(DisplayMode.allCases) { mode in
                            Text(mode.label).tag(mode.rawValue)
                        }
                    }
                    .pickerStyle(.segmented)
                }

                Section("Photo server") {
                    if RustFrameClient.isConfigured(hostURL) {
                        Text(hostURL)
                            .font(.body.monospaced())
                            .foregroundStyle(.secondary)
                            .lineLimit(2)
                    } else {
                        Text("No server set — add a URL in Settings.")
                            .foregroundStyle(.secondary)
                    }
                    Text("Edit the URL in full Settings.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                Section {
                    Button {
                        openSettings()
                    } label: {
                        Label("Full Settings", systemImage: "gearshape.fill")
                    }
                }
            }
            .navigationTitle("Art & Photos")
            .task { await loadChannels() }
            .onChange(of: channelID) { _, newValue in
                ServerConfig.rustFrameChannelID = newValue
            }
            .onChange(of: displayModeRaw) { _, newValue in
                ServerConfig.displayMode = DisplayMode.fromStored(newValue)
            }
        }
    }

    private func loadChannels() async {
        loading = true
        error = nil
        guard RustFrameClient.isConfigured(hostURL) else {
            channels = []
            error = "Set a photo server URL in Settings."
            loading = false
            return
        }
        do {
            let list = try await RustFrameClient.fetchChannels(baseURL: hostURL)
            channels = list
            if !list.contains(where: { $0.id == channelID }), let first = list.first {
                channelID = first.id
            }
        } catch {
            self.error = error.localizedDescription
        }
        loading = false
    }
}
