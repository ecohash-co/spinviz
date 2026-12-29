import SwiftUI
import MetalKit

public struct VisualizerView: UIViewRepresentable {
    public init() {}

    public func makeUIView(context: Context) -> MTKView {
        let view = MTKView()
        view.clearColor = MTLClearColor(red: 0.05, green: 0.07, blue: 0.12, alpha: 1.0)
        return view
    }

    public func updateUIView(_ uiView: MTKView, context: Context) {
        // TODO: drive Metal renderer with PCM/FFT data
    }
}
