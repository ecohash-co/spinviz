// ABOUTME: App Store v1 feature surface — what is public vs homelab-only.
// ABOUTME: Doorbell/camera is hidden on device binaries; simulator keeps it for tests.

import Foundation

/// Public App Store v1 exposes the visualizer, Demo Mode, and optional Art & Photos.
/// Doorbell / camera overlay stays in the tree (and in logic tests) but is not
/// reachable on a device binary — App Review must not see a camera feature.
enum StoreSurface {
    /// Device TestFlight / App Store binaries never expose doorbell/camera.
    /// Simulator builds keep it so HUD/logic tests still compile and run.
    static var doorbellExposed: Bool {
        doorbellExposed(simulator: isSimulator)
    }

    /// Testable form — pass `simulator: false` to assert the store-device shape.
    static func doorbellExposed(simulator: Bool) -> Bool {
        simulator
    }

    private static var isSimulator: Bool {
        #if targetEnvironment(simulator)
        true
        #else
        false
        #endif
    }
}
