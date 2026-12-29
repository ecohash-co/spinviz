// ABOUTME: About / Open-Source Licenses screen (Settings → About). The in-app LGPL-2.1
// ABOUTME: surface for libprojectM: attribution, source/patch locations, the dynamic-link
// ABOUTME: replaceability statement, Milkdrop preset community credit, and the full
// ABOUTME: license text loaded from the bundled LICENSE.LGPL resource. Also surfaces
// ABOUTME: third-party notices (Starscream, swift-opus/libopus, libFLAC, libogg, and
// ABOUTME: Milkdrop preset provenance) from the bundled NOTICE.thirdparty.md resource.
//
// Styling matches SettingsView (dark cards, sectionLabel headers, 10-foot type).
// tvOS has no web browser, so URLs are shown as selectable-looking text rows, not links.
// The long license text is split into paragraph chunks that are individually focusable so
// the Siri-remote D-pad scrolls through it naturally.

import SwiftUI

struct AboutLicensesView: View {
    @Environment(\.dismiss) private var dismiss

    /// Hidden developer-logging toggle: 7 clicks on the Version card flip the
    /// persisted RemoteLog opt-in (TestFlight only has any effect; see RemoteLogGate).
    @State private var devClicks = DevLoggingClickCounter()
    @State private var devLoggingBanner: String?

    /// Full LGPL-2.1 text, shipped as a bundle resource (see project.yml:
    /// `../projectm-tvos/LICENSE.LGPL`, buildPhase: resources).
    private static let licenseText: String = {
        guard
            let url = Bundle.main.url(forResource: "LICENSE", withExtension: "LGPL"),
            let text = try? String(contentsOf: url, encoding: .utf8)
        else {
            return "The bundled LICENSE.LGPL resource could not be loaded. "
                + "The GNU LGPL-2.1 text is available at gnu.org/licenses/old-licenses/lgpl-2.1.html."
        }
        return text
    }()

    /// The license split into focusable paragraph chunks so the remote can scroll it.
    private static let licenseParagraphs: [String] =
        licenseText
            .components(separatedBy: "\n\n")
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }

    /// Third-party notices for SendspinKit's SPM dependencies (Starscream, swift-opus/
    /// libopus, libFLAC, libogg) + Milkdrop preset provenance, shipped as a bundle
    /// resource (see project.yml: `NOTICE.thirdparty.md`, buildPhase: resources).
    private static let thirdPartyNoticeText: String = {
        guard
            let url = Bundle.main.url(forResource: "NOTICE.thirdparty", withExtension: "md"),
            let text = try? String(contentsOf: url, encoding: .utf8)
        else {
            return "The bundled NOTICE.thirdparty.md resource could not be loaded. "
                + "See apple-tv/SpinVizTV/NOTICE.thirdparty.md in the SpinViz TV source repository."
        }
        return text
    }()

    /// The third-party notice text split into focusable paragraph chunks so the remote
    /// can scroll it, same treatment as `licenseParagraphs`.
    private static let thirdPartyNoticeParagraphs: [String] =
        thirdPartyNoticeText
            .components(separatedBy: "\n\n")
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }

    private var appVersion: String {
        let info = Bundle.main.infoDictionary
        let short = info?["CFBundleShortVersionString"] as? String ?? "?"
        let build = info?["CFBundleVersion"] as? String ?? "?"
        return "\(short) (build \(build))"
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 48) {
                Text("About & Open-Source Licenses")
                    .font(.system(size: 56, weight: .bold, design: .rounded))
                    .foregroundStyle(.white)

                aboutSection
                projectMSection
                presetsSection
                thirdPartySection
                licenseSection

                Button("Done") { dismiss() }
                    .font(.title3)
            }
            .padding(80)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    // MARK: - App

    private var aboutSection: some View {
        VStack(alignment: .leading, spacing: 14) {
            sectionLabel("SpinViz TV")
            row("Version", appVersion)
            Text("A Sendspin player and music visualizer for Music Assistant.")
                .font(.title3)
                .foregroundStyle(.white.opacity(0.75))
            if let devLoggingBanner {
                Text(devLoggingBanner)
                    .font(.callout.weight(.semibold))
                    .foregroundStyle(.yellow)
                    .transition(.opacity)
            }
        }
        .cardBackground()
        .focusable()
        // Select on the focused card counts toward the hidden 7-click toggle.
        .onTapGesture { registerVersionClick() }
    }

    private func registerVersionClick() {
        guard devClicks.registerClick() else { return }
        let on = RemoteLog.toggleDevLoggingOptIn()
        let message = on
            ? "Developer logging ON — takes effect on next launch"
            : "Developer logging OFF — takes effect on next launch"
        withAnimation { devLoggingBanner = message }
        Task { @MainActor in
            try? await Task.sleep(for: .seconds(4))
            if devLoggingBanner == message {
                withAnimation { devLoggingBanner = nil }
            }
        }
    }

    // MARK: - projectM (LGPL-2.1)

    private var projectMSection: some View {
        VStack(alignment: .leading, spacing: 16) {
            sectionLabel("Visualizer engine — projectM")
            Text("projectM (libprojectM 4)")
                .font(.title2.weight(.semibold))
                .foregroundStyle(.white)
            Text("SpinViz renders its visuals with libprojectM, the open-source Milkdrop-compatible visualizer engine, © the projectM contributors. Licensed under the GNU Lesser General Public License v2.1 (LGPL-2.1) — full text below.")
                .font(.title3)
                .foregroundStyle(.white.opacity(0.75))
                .fixedSize(horizontal: false, vertical: true)

            row("Version", "4.1.0 (upstream commit 98101f56feea576f8e240061c457541abc797aa1)")
            row("Source code", "github.com/projectM-visualizer/projectm")
            row("Our patches & build recipe", "github.com/ecohash-co/spinviz — projectm-tvos/ (patches/tvos-gles30.patch + build-projectm-tvos.sh)")

            Text("Dynamically linked and replaceable: libprojectM is NOT compiled into the SpinViz executable. It ships as a separate dynamic framework (libprojectM-4.framework) inside this app bundle, so you can relink or substitute your own build of the library, as the LGPL provides. The complete corresponding source for the version we ship — the pinned upstream commit, our single tvOS GLES-3.0 patch, and the exact build script — is published at the patches location above.")
                .font(.callout)
                .foregroundStyle(.white.opacity(0.6))
                .fixedSize(horizontal: false, vertical: true)
        }
        .cardBackground()
        .focusable()
    }

    // MARK: - Preset community

    private var presetsSection: some View {
        VStack(alignment: .leading, spacing: 14) {
            sectionLabel("Presets")
            Text("Milkdrop preset community")
                .font(.title2.weight(.semibold))
                .foregroundStyle(.white)
            Text("The bundled visual presets are the work of the Milkdrop / projectM preset community — thousands of artists who have shared their presets openly over two decades. Thank you; the visuals are yours.")
                .font(.title3)
                .foregroundStyle(.white.opacity(0.75))
                .fixedSize(horizontal: false, vertical: true)
        }
        .cardBackground()
        .focusable()
    }

    // MARK: - Third-party libraries (Starscream, swift-opus, libopus, libFLAC, libogg)

    private var thirdPartySection: some View {
        VStack(alignment: .leading, spacing: 16) {
            sectionLabel("Third-party libraries")
            Text("Starscream · swift-opus · libopus · libFLAC · libogg")
                .font(.title2.weight(.semibold))
                .foregroundStyle(.white)
            Text("SendspinKit, the SendSpin protocol client SpinViz is built on, links four open-source libraries: Starscream (WebSocket transport, Apache-2.0), swift-opus and the libopus codec it embeds (Opus audio decode, BSD 3-Clause), and libFLAC and libogg (lossless audio decode, BSD 3-Clause, © Xiph.Org Foundation). Full attribution and license text for each, plus provenance for the bundled Milkdrop preset collection, are below.")
                .font(.title3)
                .foregroundStyle(.white.opacity(0.75))
                .fixedSize(horizontal: false, vertical: true)

            ForEach(Array(Self.thirdPartyNoticeParagraphs.enumerated()), id: \.offset) { _, paragraph in
                Text(paragraph)
                    .font(.system(size: 24, design: .monospaced))
                    .foregroundStyle(.white.opacity(0.7))
                    .fixedSize(horizontal: false, vertical: true)
                    .focusable()
            }
        }
        .cardBackground()
    }

    // MARK: - Full LGPL-2.1 text

    private var licenseSection: some View {
        VStack(alignment: .leading, spacing: 24) {
            sectionLabel("GNU Lesser General Public License v2.1 — full text")
            ForEach(Array(Self.licenseParagraphs.enumerated()), id: \.offset) { _, paragraph in
                Text(paragraph)
                    .font(.system(size: 24, design: .monospaced))
                    .foregroundStyle(.white.opacity(0.7))
                    .fixedSize(horizontal: false, vertical: true)
                    .focusable()
            }
        }
        .cardBackground()
    }

    // MARK: - Helpers (mirrors SettingsView styling)

    private func sectionLabel(_ text: String) -> some View {
        Text(text.uppercased())
            .font(.headline)
            .tracking(1.5)
            .foregroundStyle(.white.opacity(0.45))
    }

    private func row(_ label: String, _ value: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(label.uppercased())
                .font(.caption)
                .tracking(1.2)
                .foregroundStyle(.white.opacity(0.4))
            Text(value)
                .font(.title3.weight(.medium))
                .foregroundStyle(.white)
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}
