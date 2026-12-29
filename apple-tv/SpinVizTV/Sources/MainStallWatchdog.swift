// ABOUTME: Samples the MAIN thread's call stack WHILE it is blocked.
// ABOUTME: Build 47 proved the hitch is a 140 ms main stall between cheap fluid frames.

import Darwin
import Foundation
import QuartzCore

enum MainStallWatchdog {
    private static let startLock = NSLock()
    private nonisolated(unsafe) static var started = false
    private nonisolated(unsafe) static var mainMach: thread_t = 0

    static func start() {
        startLock.lock()
        defer { startLock.unlock() }
        guard !started else { return }
        started = true
        mainMach = pthread_mach_thread_np(pthread_self())
        Thread.detachNewThread {
            Thread.current.name = "spin.main-stall"
            let ping = Ping()
            while true {
                Thread.sleep(forTimeInterval: 0.05)
                ping.done = false
                let t0 = CACurrentMediaTime()
                DispatchQueue.main.async { ping.done = true }
                var waited: TimeInterval = 0
                while !ping.done && waited < 0.08 {
                    Thread.sleep(forTimeInterval: 0.01)
                    waited = CACurrentMediaTime() - t0
                }
                if ping.done { continue }
                let stack = sampleMainThread(mainMach)
                while !ping.done {
                    Thread.sleep(forTimeInterval: 0.01)
                }
                let ms = Int(((CACurrentMediaTime() - t0) * 1000).rounded())
                let frames = stack.prefix(18).joined(separator: " | ")
                RemoteLog.shared.log(
                    "main stall wait=\(ms)ms stack=[\(frames)]",
                    level: "warn", category: "visuals"
                )
            }
        }
    }
}

private final class Ping: @unchecked Sendable {
    var done = false
}

#if arch(arm64)
private let kARM_THREAD_STATE64: thread_state_flavor_t = 6

private func sampleMainThread(_ mach: thread_t) -> [String] {
    guard mach != 0, thread_suspend(mach) == KERN_SUCCESS else { return ["suspend-failed"] }
    defer { _ = thread_resume(mach) }

    var state = arm_thread_state64_t()
    var count = mach_msg_type_number_t(
        MemoryLayout<arm_thread_state64_t>.size / MemoryLayout<UInt32>.size
    )
    let kr = withUnsafeMutablePointer(to: &state) { ptr -> kern_return_t in
        ptr.withMemoryRebound(to: natural_t.self, capacity: Int(count)) { raw in
            thread_get_state(mach, kARM_THREAD_STATE64, raw, &count)
        }
    }
    guard kr == KERN_SUCCESS else { return ["get-state-\(kr)"] }

    let regs = arm64Regs(state)
    var frames: [String] = [symbol(regs.pc), symbol(regs.lr)]
    var fp = UInt(regs.fp)
    for _ in 0..<16 {
        guard fp != 0, fp % 8 == 0 else { break }
        guard let frame = UnsafePointer<UInt>(bitPattern: fp) else { break }
        let nextFp = frame[0]
        let ret = frame[1]
        if nextFp == 0 || ret == 0 { break }
        frames.append(symbol(ret))
        if nextFp == fp { break }
        fp = nextFp
    }
    return frames
}

private func arm64Regs(_ state: arm_thread_state64_t) -> (pc: UInt64, lr: UInt64, fp: UInt64) {
    var pc: UInt64 = 0, lr: UInt64 = 0, fp: UInt64 = 0
    let m = Mirror(reflecting: state)
    for c in m.children {
        guard let label = c.label else { continue }
        let v: UInt64
        if let u = c.value as? UInt64 {
            v = u
        } else if let p = c.value as? UnsafeRawPointer {
            v = UInt64(UInt(bitPattern: p))
        } else {
            continue
        }
        switch label {
        case "__pc", "__opaque_pc": pc = v
        case "__lr", "__opaque_lr": lr = v
        case "__fp", "__opaque_fp": fp = v
        default: break
        }
    }
    if pc == 0 {
        // Layout: __x[29], then fp, lr, sp, pc (each UInt64) on non-PAC SDKs.
        let words = withUnsafeBytes(of: state) { Array($0.bindMemory(to: UInt64.self)) }
        if words.count >= 33 {
            fp = words[29]; lr = words[30]; pc = words[32]
        }
    }
    return (pc, lr, fp)
}

private func symbol(_ addr: UInt) -> String {
    guard addr != 0, let ptr = UnsafeRawPointer(bitPattern: addr) else { return "0x0" }
    var info = Dl_info()
    guard dladdr(ptr, &info) != 0 else {
        return String(format: "0x%llx", UInt64(addr))
    }
    let name = info.dli_sname.map { String(cString: $0) } ?? "?"
    let off = addr - UInt(bitPattern: info.dli_saddr)
    return "\(name)+\(off)"
}

private func symbol(_ addr: UInt64) -> String { symbol(UInt(addr)) }
#else
private func sampleMainThread(_ mach: thread_t) -> [String] { ["not-arm64"] }
#endif
