// ABOUTME: The tvOS Vibes browser — an inline leading-side panel over the visualizer:
// ABOUTME: pinned header + one scrolling body (vibe/shuffle/duration/settings + presets)
// ABOUTME: + pinned one-line footer. Owns its @FocusState; opens at the current preset
// ABOUTME: with a pending focus token (revisioned), and re-anchors by stable preset id.

import SwiftUI

struct VibeBrowserView: View {
    let state: VibeState
    /// Close (Done / Menu). ContentView returns the HUD to the Vibes button.
    var onClose: () -> Void
    /// Mutations route through ContentView so the engine playlist is re-applied in one
    /// place (the panel only renders + forwards intent).
    var onSelectVibe: (String) -> Void
    var onSetShuffleMode: (VibeState.ShuffleMode) -> Void
    var onSetDuration: (Int) -> Void
    /// Selection submits the stable preset ID + the structural revision it was drawn at;
    /// ContentView resolves the engine index at execution time (no stale index).
    var onSelectPreset: (String, Int) -> Void
    /// Returns the NEW favorite state so the panel can confirm in-footer.
    var onToggleFavorite: (VibeLibrary.Preset) -> Bool
    /// Open Settings: ContentView closes Vibes first (one modal workflow at a time).
    var onOpenSettings: () -> Void
    /// Bumped by ContentView (doorbell hide / foreground) to restore the panel's focus.
    var restoreToken: Int

    /// The panel's own focus state — the only focus owner while Vibes is open.
    @FocusState private var focused: VibeBrowserFocus?

    /// Explicit scroll requests (open / structural re-anchor). Scroll output otherwise.
    @State private var scrollAnchorID: String?
    /// Pending focus request: set when the row is realized (never a blind delay).
    @State private var pendingFocus: PendingFocus?
    /// Pending focus request: set when the row is realized (never a blind delay).
    struct PendingFocus: Equatable {
        let presetID: String
        let revision: Int
    }
    /// Structural revision the panel last reconciled against.
    @State private var appliedSnapshot: VibeBrowseSnapshot
    /// Where Down from a control should enter the preset list.
    @State private var entryAnchorID: String?
    /// True after a Vibe change while focus stays on the Vibe control: Down into the list
    /// jumps to `entryAnchorID` (current preset if it survives, else first).
    @State private var redirectOnListEntry = false
    /// Late-arriving now-playing id may be adopted once while this is true.
    @State private var openRequestActive = true
    /// Last focus value we set ourselves (distinguishes user navigation from programmatic).
    @State private var lastProgrammaticFocus: VibeBrowserFocus?
    /// Last non-nil focus target, for doorbell/foreground restoration.
    @State private var lastFocusTarget: VibeBrowserFocus?
    /// Footer confirmation replaces the hint in place (constant height).
    @State private var confirmation: String?
    @State private var confirmationSerial = 0

    /// Computed once at presentation: the control to focus when no preset row can be
    /// chosen (empty list). nil when a preset row owns the open request.
    @State private var initialControlFocus: VibeBrowserFocus?
    /// `.defaultFocus` only when no preset target exists (fallback, never a race).
    @State private var defaultFocusValue: VibeBrowserFocus?

    init(
        state: VibeState,
        restoreToken: Int,
        onClose: @escaping () -> Void,
        onSelectVibe: @escaping (String) -> Void,
        onSetShuffleMode: @escaping (VibeState.ShuffleMode) -> Void,
        onSetDuration: @escaping (Int) -> Void,
        onSelectPreset: @escaping (String, Int) -> Void,
        onToggleFavorite: @escaping (VibeLibrary.Preset) -> Bool,
        onOpenSettings: @escaping () -> Void
    ) {
        self.state = state
        self.restoreToken = restoreToken
        self.onClose = onClose
        self.onSelectVibe = onSelectVibe
        self.onSetShuffleMode = onSetShuffleMode
        self.onSetDuration = onSetDuration
        self.onSelectPreset = onSelectPreset
        self.onToggleFavorite = onToggleFavorite
        self.onOpenSettings = onOpenSettings

        let snap = state.browseSnapshot
        let target = VibeBrowsePolicy.openTarget(snap, currentPresetID: state.currentPresetID)
        _appliedSnapshot = State(initialValue: snap)
        if case .preset(let id) = target {
            _pendingFocus = State(initialValue: PendingFocus(presetID: id, revision: snap.revision))
            // Rows near the top are already visible on open; an explicit center
            // scroll would push the option rows off the top of the viewport.
            let deep = (snap.index(of: id) ?? 0) >= Self.shallowRowLimit
            _scrollAnchorID = State(initialValue: deep ? id : nil)
            _entryAnchorID = State(initialValue: id)
            _initialControlFocus = State(initialValue: nil)
            _defaultFocusValue = State(initialValue: nil)
        } else {
            _pendingFocus = State(initialValue: nil)
            _scrollAnchorID = State(initialValue: nil)
            _entryAnchorID = State(initialValue: nil)
            _openRequestActive = State(initialValue: false)
            _initialControlFocus = State(initialValue: target)
            _defaultFocusValue = State(initialValue: target)
        }
    }

    var body: some View {
        ZStack(alignment: .leading) {
            // Light, stable scrim so the visualizer preview stays visible.
            Color.black.opacity(0.22)
                .ignoresSafeArea()
                .allowsHitTesting(false)
            panel
        }
        .onExitCommand(perform: onClose)
    }

    private var panel: some View {
        VStack(alignment: .leading, spacing: 0) {
            header
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 18) {
                    vibeRow
                        .id(Self.controlID("vibe"))
                    shuffleRow
                        .id(Self.controlID("shuffle"))
                    if state.browseSnapshot.showsDuration {
                        durationRow
                            .id(Self.controlID("duration"))
                    }
                    settingsRow
                        .id(Self.controlID("settings"))
                    presetHeader
                        .id(Self.controlID("preset-header"))
                    presetRows
                }
                .scrollTargetLayout()
                .padding(.horizontal, 40)
                // Focus-driven revealing of the first preset row on open scrolls the
                // list up slightly; the extra top inset keeps the VIBE label and chip
                // rail fully on screen instead of being pushed under the header.
                .padding(.top, 104)
                .padding(.bottom, 20)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            // Bottom content inset (~one preset row) so the last row can sit fully
            // above the pinned footer; scrollContent margins don't add a layout target.
            .contentMargins(.bottom, 80, for: .scrollContent)
            // ONE scroll driver: the binding is scroll output except explicit requests.
            .scrollPosition(id: $scrollAnchorID, anchor: .center)
            footer
        }
        .frame(width: 760)
        .frame(maxHeight: .infinity, alignment: .top)
        .background {
            RoundedRectangle(cornerRadius: 28, style: .continuous)
                .fill(Color.black.opacity(0.86))
                .overlay(
                    RoundedRectangle(cornerRadius: 28, style: .continuous)
                        .strokeBorder(.white.opacity(0.18), lineWidth: 1)
                )
                .ignoresSafeArea(edges: .vertical)
        }
        .padding(.leading, 48)
        .padding(.vertical, 48)
        .modifier(DefaultFocusIf(binding: $focused, value: defaultFocusValue))
        .onAppear(perform: panelDidAppear)
        .onChange(of: focused) { oldFocus, newFocus in handleFocusChange(from: oldFocus, to: newFocus) }
        .onChange(of: state.browseRevision) { _, _ in handleStructuralRevision() }
        .onChange(of: state.currentPresetID) { _, newID in adoptLateCurrent(newID) }
        .onChange(of: restoreToken) { _, _ in restoreFocus() }
    }

    // MARK: - Header (pinned)

    private var header: some View {
        HStack(spacing: 20) {
            Text("Vibes")
                .font(.system(size: 46, weight: .bold, design: .rounded))
                .foregroundStyle(.white)
                .lineLimit(1)
            Spacer(minLength: 20)
            Button(action: onClose) {
                Text("Done")
                    .font(.title3.weight(.semibold))
                    .lineLimit(1)
            }
            .buttonStyle(VibePillStyle())
            .focused($focused, equals: .done)
            .accessibilityHint("Close the Vibes browser")
        }
        .padding(.horizontal, 40)
        .padding(.top, 32)
        .padding(.bottom, 18)
        .focusSection()
    }

    // MARK: - Vibe selector

    /// Horizontal rail of vibe chips (Favorites first). Non-focusable while shuffle=All —
    /// All-mode plays the whole library regardless of vibe (Android parity).
    private var vibeRow: some View {
        let snapshot = state.browseSnapshot
        return VStack(alignment: .leading, spacing: 10) {
            sectionLabel(snapshot.isAllShuffle ? "VIBE — ALL MODE PLAYS EVERYTHING" : "VIBE")
                .lineLimit(1)
                .minimumScaleFactor(0.8)
            if snapshot.isAllShuffle {
                Text("Shuffle All plays every preset.")
                    .font(.system(size: 22, weight: .medium))
                    .foregroundStyle(.white.opacity(0.85))
                    .lineLimit(1)
            } else {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 10) {
                        ForEach(state.vibeIDs, id: \.self) { id in
                            vibeChip(id)
                                .focused($focused, equals: .vibeChip(id))
                        }
                    }
                    .padding(.vertical, 8)
                    .padding(.leading, 4)
                    // Trailing breathing room so the last/focused chip is never flush
                    // against (or clipped by) the panel's right edge.
                    .padding(.trailing, 14)
                }
                .scrollClipDisabled()
            }
        }
    }

    private func vibeChip(_ id: String) -> some View {
        let selected = id == state.selectedVibeID
        let count = state.vibePresetCount(id)
        return Button {
            onSelectVibe(id)
        } label: {
            HStack(spacing: 6) {
                if id == VibeState.favoritesVibeID {
                    Image(systemName: selected ? "heart.fill" : "heart")
                        .font(.footnote.weight(.semibold))
                }
                if selected {
                    Image(systemName: "checkmark")
                        .font(.footnote.weight(.bold))
                }
                Text("\(state.vibeDisplayName(id)) (\(count))")
                    .font(.system(size: 22, weight: selected ? .bold : .medium))
                    .lineLimit(1)
                    .fixedSize()
            }
            .foregroundStyle(selected ? .white : .white.opacity(0.82))
        }
        .buttonStyle(VibeChipStyle())
        .accessibilityLabel("\(state.vibeDisplayName(id)), \(count) presets")
        .accessibilityAddTraits(selected ? .isSelected : [])
    }

    // MARK: - Shuffle + duration

    private var shuffleRow: some View {
        VStack(alignment: .leading, spacing: 10) {
            sectionLabel("SHUFFLE")
            Picker("Shuffle", selection: shuffleBinding) {
                ForEach(VibeState.ShuffleMode.allCases) { mode in
                    Text(mode.displayName).tag(mode)
                }
            }
            .pickerStyle(.segmented)
            .frame(maxWidth: 520)
            .focused($focused, equals: .shuffle)
            .focusEffectDisabled()
            .padding(5)
            .overlay(focusRing(visible: focused == .shuffle))
        }
    }

    private var durationRow: some View {
        VStack(alignment: .leading, spacing: 10) {
            sectionLabel("SWITCH EVERY")
            Picker("Switch every", selection: durationBinding) {
                ForEach(VibeState.shuffleDurations, id: \.self) { secs in
                    Text("\(secs)s").tag(secs)
                }
            }
            .pickerStyle(.segmented)
            .frame(maxWidth: 520)
            .focused($focused, equals: .duration)
            .focusEffectDisabled()
            .padding(5)
            .overlay(focusRing(visible: focused == .duration))
        }
    }

    private var shuffleBinding: Binding<VibeState.ShuffleMode> {
        Binding(get: { state.shuffleMode }, set: { onSetShuffleMode($0) })
    }

    private var durationBinding: Binding<Int> {
        Binding(get: { state.shuffleDuration }, set: { onSetDuration($0) })
    }

    // MARK: - Settings row

    private var settingsRow: some View {
        Button(action: onOpenSettings) {
            HStack(spacing: 12) {
                Image(systemName: "gearshape.fill")
                    .font(.title3)
                Text("Settings")
                    .font(.title3.weight(.semibold))
                    .lineLimit(1)
                Spacer(minLength: 12)
                Text("Closes Vibes")
                    .font(.system(size: 20, weight: .medium))
                    .foregroundStyle(.white.opacity(0.82))
                    .lineLimit(1)
            }
        }
        .buttonStyle(VibeRowStyle(isCurrent: false))
        .focused($focused, equals: .settings)
        .accessibilityHint("Closes Vibes and opens Settings")
    }

    // MARK: - Preset list

    private var presetHeader: some View {
        VStack(alignment: .leading, spacing: 4) {
            sectionLabel("PRESETS (\(state.browseSnapshot.count))")
        }
        .padding(.top, 6)
    }

    @ViewBuilder
    private var presetRows: some View {
        let snapshot = state.browseSnapshot
        if snapshot.isEmpty {
            emptyCard(snapshot)
        } else {
            ForEach(snapshot.presets) { preset in
                VibePresetRow(
                    state: state,
                    preset: preset,
                    showCategory: snapshot.isAllShuffle || snapshot.isFavoritesScope,
                    focused: $focused,
                    onSelect: { id in
                        onSelectPreset(id, snapshot.revision)
                        showConfirmation("▶ \(preset.displayName)")
                    },
                    onToggleFavorite: { preset in
                        let nowFavorite = onToggleFavorite(preset)
                        showConfirmation(nowFavorite
                                         ? "♥ Added — \(preset.displayName)"
                                         : "Removed — \(preset.displayName)")
                    },
                    onRealized: { id in consumePendingIfMatches(id) }
                )
                .id(preset.id)
            }
        }
    }

    private func emptyCard(_ snapshot: VibeBrowseSnapshot) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            if snapshot.isFavoritesScope {
                Label("No favorites yet", systemImage: "heart")
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(.white)
                Text("Hold Select on any preset, then choose Add to Favorites.")
                    .font(.system(size: 24, weight: .medium))
                    .foregroundStyle(.white.opacity(0.88))
                    .fixedSize(horizontal: false, vertical: true)
                Text("Favorites from the stage long-press appear here too.")
                    .font(.system(size: 20, weight: .medium))
                    .foregroundStyle(.white.opacity(0.8))
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                Text("No presets in this vibe.")
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(.white)
            }
        }
        .cardBackground()
    }

    // MARK: - Footer (pinned, constant height)

    private var footer: some View {
        Text(confirmation ?? Self.hintText)
            .font(.system(size: 22, weight: .medium))
            .foregroundStyle(confirmation != nil ? .white : .white.opacity(0.82))
            .lineLimit(1)
            .minimumScaleFactor(0.8)
            .truncationMode(.tail)
            .frame(maxWidth: .infinity, alignment: .leading)
            .frame(height: 34)
            .padding(.horizontal, 40)
            .padding(.top, 10)
            .padding(.bottom, 24)
            .overlay(alignment: .top) {
                // Hairline separating the scrolling body from the pinned footer strip.
                Rectangle()
                    .fill(.white.opacity(0.12))
                    .frame(height: 1)
            }
    }

    private static let hintText = "Select: preview · Hold Select: Favorite"

    /// Rows this close to the top are already visible on open (no explicit scroll).
    private static let shallowRowLimit = 5



    private func showConfirmation(_ text: String) {
        confirmation = text
        confirmationSerial += 1
        let serial = confirmationSerial
        Task { @MainActor in
            try? await Task.sleep(for: .seconds(2))
            if confirmationSerial == serial { confirmation = nil }
        }
    }


    // MARK: - Chrome

    private func sectionLabel(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 20, weight: .semibold))
            .tracking(1.2)
            .foregroundStyle(.white.opacity(0.82))
            .lineLimit(1)
    }

    private func focusRing(visible: Bool) -> some View {
        RoundedRectangle(cornerRadius: 12, style: .continuous)
            .strokeBorder(Color.white, lineWidth: visible ? 4 : 0)
            .opacity(visible ? 1 : 0)
            .animation(.easeOut(duration: 0.12), value: visible)
    }

    private static func controlID(_ name: String) -> String { "ctl:\(name)" }

    // MARK: - Focus choreography

    private func panelDidAppear() {
        if let target = initialControlFocus {
            setProgrammaticFocus(target)
        }
    }

    /// Complete the pending focus token when its row is realized at the right revision.
    /// The token is cleared by `handleFocusChange` once the focus actually lands, so a
    /// failed assign retries on the next runloop turn instead of stranding focus.
    private func consumePendingIfMatches(_ presetID: String) {
        guard let pending = pendingFocus,
              pending.presetID == presetID,
              pending.revision == appliedSnapshot.revision else { return }
        applyPresetFocusIfPending(presetID, revision: pending.revision, retries: 3)
    }

    /// Assign @FocusState to a realized preset row if the pending token is still valid
    /// for that revision; retry a couple of runloop turns if the row isn't focusable yet
    /// (bounded — never a blind long delay).
    private func applyPresetFocusIfPending(_ presetID: String, revision: Int, retries: Int) {
        DispatchQueue.main.async {
            guard let pending = pendingFocus,
                  pending.presetID == presetID,
                  pending.revision == revision,
                  appliedSnapshot.revision == revision else { return }
            if focused != .preset(presetID) {
                lastProgrammaticFocus = .preset(presetID)
                focused = .preset(presetID)
            }
            if focused == .preset(presetID) || retries <= 0 { return }
            applyPresetFocusIfPending(presetID, revision: revision, retries: retries - 1)
        }
    }

    private func setProgrammaticFocus(_ target: VibeBrowserFocus, force: Bool = false) {
        guard force || focused != target else { return }
        lastProgrammaticFocus = target
        DispatchQueue.main.async {
            if force && focused == target { focused = nil }
            if focused != target { focused = target }
        }
    }

    private func handleFocusChange(from oldFocus: VibeBrowserFocus?, to newFocus: VibeBrowserFocus?) {
        guard let newFocus else { return }
        lastFocusTarget = newFocus
        if newFocus == lastProgrammaticFocus {
            // Our own focus move — not user navigation.
            lastProgrammaticFocus = nil
            if case .preset(let id) = newFocus {
                entryAnchorID = id
                if pendingFocus?.presetID == id { pendingFocus = nil }
            }
            return
        }
        // User navigated: cancel any pending open/structural focus request immediately.
        pendingFocus = nil
        openRequestActive = false
        if case .preset(let id) = newFocus {
            entryAnchorID = id
            // Down from a control after a Vibe change enters at the list-entry anchor
            // (current preset if it survives, else first) with one alignment request.
            if let old = oldFocus, old.isControl, redirectOnListEntry,
               let anchor = entryAnchorID, anchor != id,
               appliedSnapshot.contains(anchor) {
                requestPresetFocus(anchor, scroll: true)
            }
        }
        redirectOnListEntry = false
    }

    private func requestPresetFocus(_ presetID: String, scroll: Bool) {
        let revision = appliedSnapshot.revision
        pendingFocus = PendingFocus(presetID: presetID, revision: revision)
        if scroll && (appliedSnapshot.index(of: presetID) ?? 0) >= Self.shallowRowLimit {
            scrollAnchorID = presetID
        }
        // If the row is ALREADY realized, onAppear won't fire again — assign focus
        // directly (ignored by SwiftUI for an unrealized row; the pending token then
        // completes from the row's onAppear). Revision-checked so a stale target can
        // never steal focus after a newer structural change.
        applyPresetFocusIfPending(presetID, revision: revision, retries: 3)
    }

    /// Structural revision changed (vibe / shuffle order / favorites membership).
    private func handleStructuralRevision() {
        let old = appliedSnapshot
        let new = state.browseSnapshot
        guard old.revision != new.revision else { return }
        appliedSnapshot = new
        // A stale pending token from the previous revision must never steal focus.
        pendingFocus = nil
        openRequestActive = false
        let decision = VibeBrowsePolicy.reanchor(
            old: old,
            new: new,
            focused: focused,
            currentPresetID: state.currentPresetID
        )
        switch VibeBrowsePolicy.classify(old: old, new: new) {
        case .vibe:
            entryAnchorID = decision.anchorPresetID
            redirectOnListEntry = true
            if let target = decision.focus { setProgrammaticFocus(target) }

        case .favoritesMembership:
            entryAnchorID = decision.anchorPresetID
            redirectOnListEntry = false
            switch decision.focus {
            case .preset(let id):
                // The next/previous row occupies the removed row's slot — already visible.
                setProgrammaticFocus(.preset(id))
                entryAnchorID = id
            case .some(let other):
                setProgrammaticFocus(other)
            case .none:
                break
            }

        case .order:
            entryAnchorID = decision.anchorPresetID
            redirectOnListEntry = false
            switch decision.focus {
            case .preset(let id):
                if oldFocusPresetID() == id {
                    // Surviving focused preset: focus is already there, no scroll.
                    setProgrammaticFocus(.preset(id))
                } else {
                    requestPresetFocus(id, scroll: true)
                }
                entryAnchorID = id
            case .some(let other):
                setProgrammaticFocus(other)
            case .none:
                break
            }
        }
    }

    private func oldFocusPresetID() -> String? {
        if case .preset(let id) = focused { return id }
        return nil
    }

    /// A late-arriving now-playing id is adopted once only while the open request is
    /// still active and the user has not navigated; otherwise it only updates glyphs.
    private func adoptLateCurrent(_ newID: String?) {
        guard openRequestActive, let id = newID, appliedSnapshot.contains(id) else { return }
        if case .preset(let focusedID) = focused, focusedID == id { return }
        if pendingFocus?.presetID == id { return }
        openRequestActive = false
        entryAnchorID = id
        requestPresetFocus(id, scroll: true)
    }

    /// Doorbell hide / foreground: put focus back on the last valid Vibes target.
    private func restoreFocus() {
        let snapshot = appliedSnapshot
        if let last = lastFocusTarget, isValid(last, in: snapshot) {
            switch last {
            case .preset(let id):
                if snapshot.count > 0 {
                    requestPresetFocus(id, scroll: true)
                } else {
                    setProgrammaticFocus(VibeBrowsePolicy.openTarget(snapshot, currentPresetID: state.currentPresetID),
                                         force: true)
                }
            case .vibeChip:
                setProgrammaticFocus(snapshot.isAllShuffle ? .shuffle : last, force: true)
            default:
                setProgrammaticFocus(last, force: true)
            }
        } else {
            setProgrammaticFocus(VibeBrowsePolicy.openTarget(snapshot, currentPresetID: state.currentPresetID),
                                 force: true)
        }
    }

    private func isValid(_ target: VibeBrowserFocus, in snapshot: VibeBrowseSnapshot) -> Bool {
        switch target {
        case .done, .shuffle, .settings:
            return true
        case .duration:
            return snapshot.showsDuration
        case .vibeChip(let id):
            return !snapshot.isAllShuffle && state.vibeIDs.contains(id)
        case .preset(let id):
            return snapshot.contains(id)
        }
    }
}

// MARK: - Preset row (only reads now-playing/favorite metadata in its own body)

private struct VibePresetRow: View {
    let state: VibeState
    let preset: VibeLibrary.Preset
    let showCategory: Bool
    @FocusState.Binding var focused: VibeBrowserFocus?
    var onSelect: (String) -> Void
    var onToggleFavorite: (VibeLibrary.Preset) -> Void
    var onRealized: (String) -> Void

    var body: some View {
        let isCurrent = preset.id == state.currentPresetID
        let isFavorite = state.isFavorite(preset.id)
        Button {
            onSelect(preset.id)
        } label: {
            HStack(spacing: 14) {
                // Non-color now-playing cue: filled play glyph + bold name.
                Image(systemName: "play.fill")
                    .font(.callout.weight(.bold))
                    .foregroundStyle(.white.opacity(isCurrent ? 1 : 0))
                    .accessibilityHidden(!isCurrent)
                Text(preset.displayName)
                    .font(.title3.weight(isCurrent ? .bold : .regular))
                    .foregroundStyle(.white)
                    .lineLimit(1)
                    .truncationMode(.tail)
                if showCategory {
                    Text(preset.category)
                        .font(.system(size: 20, weight: .medium))
                        .foregroundStyle(.white.opacity(0.8))
                        .lineLimit(1)
                }
                Spacer(minLength: 12)
                if isCurrent {
                    Text("NOW")
                        .font(.system(size: 16, weight: .bold))
                        .tracking(1.0)
                        .foregroundStyle(.white)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 3)
                        .background(Capsule().fill(.white.opacity(0.18)))
                        .overlay(Capsule().stroke(.white.opacity(0.6), lineWidth: 1))
                        .lineLimit(1)
                }
                if isFavorite {
                    Image(systemName: "heart.fill")
                        .font(.callout)
                        .foregroundStyle(.pink)
                        .accessibilityLabel("Favorite")
                }
            }
        }
        .buttonStyle(VibeRowStyle(isCurrent: isCurrent))
        .focused($focused, equals: .preset(preset.id))
        .contextMenu {
            Button {
                onToggleFavorite(preset)
            } label: {
                Label(isFavorite ? "Remove from Favorites" : "Add to Favorites",
                      systemImage: isFavorite ? "heart.slash" : "heart")
            }
        }
        .onAppear { onRealized(preset.id) }
        .accessibilityLabel("\(preset.displayName)\(isCurrent ? ", now playing" : "")\(isFavorite ? ", favorite" : "")")
    }
}

// MARK: - Focus chrome (HUD pattern: system focus effect off, our own high-contrast chrome)

private struct VibeRowStyle: ButtonStyle {
    let isCurrent: Bool
    func makeBody(configuration: Configuration) -> some View {
        VibeRowChrome(configuration: configuration, isCurrent: isCurrent)
    }
}

private struct VibeRowChrome: View {
    let configuration: ButtonStyleConfiguration
    let isCurrent: Bool
    @Environment(\.isFocused) private var focused

    var body: some View {
        configuration.label
            .padding(.horizontal, 18)
            .padding(.vertical, 11)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(
                        focused ? Color.white.opacity(0.30)
                            : (configuration.isPressed ? Color.white.opacity(0.22)
                                : (isCurrent ? Color.white.opacity(0.12) : Color.white.opacity(0.05)))
                    )
            )
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(
                        focused ? Color.white : Color.white.opacity(isCurrent ? 0.5 : 0.14),
                        lineWidth: focused ? 4 : (isCurrent ? 2 : 1)
                    )
            )
            .overlay(alignment: .leading) {
                // Non-color focus cue: bright leading bar (also the pressed cue stays
                // distinct via fill; now-playing via glyph/NOW pill).
                if focused {
                    Capsule()
                        .fill(Color.white)
                        .frame(width: 6, height: 34)
                        .padding(.leading, 6)
                }
            }
            .contentShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
            .animation(.easeOut(duration: 0.12), value: focused)
            .focusEffectDisabled()
    }
}

private struct VibeChipStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        VibeChipChrome(configuration: configuration)
    }
}

private struct VibeChipChrome: View {
    let configuration: ButtonStyleConfiguration
    @Environment(\.isFocused) private var focused

    var body: some View {
        configuration.label
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(focused ? Color.white.opacity(0.32)
                          : (configuration.isPressed ? Color.white.opacity(0.24) : Color.white.opacity(0.08)))
            )
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(
                        focused ? Color.white : Color.white.opacity(0.18),
                        lineWidth: focused ? 4 : 1
                    )
            )
            .overlay(alignment: .bottom) {
                if focused {
                    Capsule()
                        .fill(Color.white)
                        .frame(height: 5)
                        .padding(.horizontal, 12)
                        .offset(y: -3)
                }
            }
            .contentShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
            .animation(.easeOut(duration: 0.12), value: focused)
            .focusEffectDisabled()
    }
}

private struct VibePillStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        VibePillChrome(configuration: configuration)
    }
}

private struct VibePillChrome: View {
    let configuration: ButtonStyleConfiguration
    @Environment(\.isFocused) private var focused

    var body: some View {
        configuration.label
            .padding(.horizontal, 24)
            .padding(.vertical, 12)
            .foregroundStyle(.white)
            .background(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(focused ? Color.white.opacity(0.32)
                          : (configuration.isPressed ? Color.white.opacity(0.24) : Color.white.opacity(0.10)))
            )
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(focused ? Color.white : Color.white.opacity(0.22), lineWidth: focused ? 4 : 1)
            )
            .contentShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
            .animation(.easeOut(duration: 0.12), value: focused)
            .focusEffectDisabled()
    }
}

/// Applies `.defaultFocus` only when there is an actual fallback value (empty list);
/// never while a preset row owns the open request.
private struct DefaultFocusIf: ViewModifier {
    var binding: FocusState<VibeBrowserFocus?>.Binding
    let value: VibeBrowserFocus?

    func body(content: Content) -> some View {
        if let value {
            content.defaultFocus(binding, value)
        } else {
            content
        }
    }
}
